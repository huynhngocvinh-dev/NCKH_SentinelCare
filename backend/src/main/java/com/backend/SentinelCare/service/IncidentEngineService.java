package com.backend.SentinelCare.service;

import com.backend.SentinelCare.dto.CameraWebhookRequest;
import com.backend.SentinelCare.dto.IotEventRequest;
import com.backend.SentinelCare.dto.IotAlertCommand;
import com.backend.SentinelCare.model.*;
import com.backend.SentinelCare.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;

@Service
@Slf4j
@RequiredArgsConstructor
public class IncidentEngineService {

    private final FallIncidentRepository incidentRepository;
    private final IotDeviceRepository iotDeviceRepository;
    private final SensorDataRepository sensorDataRepository;
    private final CameraDeviceRepository cameraDeviceRepository;
    private final CameraHistoryRepository cameraHistoryRepository;

    private final IncidentFusionService fusionService;
    private final IncidentNotificationService notificationService;
    private final IncidentTimerService timerService;
    private final TransactionTemplate txTemplate;
    private static final int IOT_CONFIRM_TIMEOUT_SECONDS = 25;

    // 1. TIẾP NHẬN CAMERA WEBHOOK: Bỏ qua đếm ngược 25s, cảnh báo ngay
    @Transactional
    public FallIncident processCameraWebhook(CameraWebhookRequest request) {
        String camCode = request.getCameraCode() != null ? request.getCameraCode() : "CAM_DEFAULT";

        // Camera phải được đăng ký trước (gắn với địa chỉ của 1 tài khoản), không tự
        // tạo camera
        CameraDevice camera = cameraDeviceRepository.findByCameraCode(camCode)
                .orElseThrow(() -> new RuntimeException(
                        "Camera '" + camCode + "' chưa được đăng ký với tài khoản nào!"));

        saveCameraRawHistory(request);

        // Dung hợp sự cố và đặt trạng thái CONFIRMED_FALL & CALL_NOT_STARTED
        FallIncident incident = fusionService.fuseCameraEvent(camera, request);
        incident.setStatus(FallIncident.IncidentStatus.CONFIRMED_FALL);
        incident.setCallEscalationStatus(FallIncident.CallEscalationStatus.CALL_NOT_STARTED);
        incident = incidentRepository.save(incident);

        log.warn("[CAMERA AI] Phat hien te nga! Bat dau phat canh bao ngay lap tuc.");
        triggerEscalationWorkflow(incident);

        return incident;
    }

    // 2. TIẾP NHẬN IOT EVENT: Đếm ngược 25s & Cảnh báo về thiết bị đeo
    @Transactional
    public FallIncident processIotEvent(IotEventRequest request) {
        Optional<IotDevice> deviceOpt = iotDeviceRepository.findByDeviceSerial(request.getDeviceSerial());
        if (deviceOpt.isEmpty()) {
            log.warn("Thiet bi IoT chua dang ky: {}", request.getDeviceSerial());
            return null;
        }

        IotDevice device = deviceOpt.get();

        // Mọi tín hiệu từ thiết bị đều cập nhật trạng thái kết nối và pin
        updateDeviceStatus(device, request);

        // Tín hiệu định kỳ (không phải sự cố): chỉ cập nhật trạng thái thiết bị
        if ("HEARTBEAT".equalsIgnoreCase(request.getEventType())) {
            return null;
        }

        saveRawSensorData(request, device);
        MonitoredSubject patient = device.getMonitoredSubject();

        // TH1: Bấm 3 lần để HỦY (Báo nhầm)
        if ("CANCEL".equalsIgnoreCase(request.getEventType()) || "CANCEL_3X".equalsIgnoreCase(request.getEventType())) {
            cancelActiveIncident(patient != null ? patient.getId() : null);
            return null;
        }

        // TH2: Bấm 1 lần xác nhận ngã / Bấm SOS
        if ("SOS_NOW".equalsIgnoreCase(request.getEventType())
                || "CONFIRM_NOW".equalsIgnoreCase(request.getEventType())) {
            log.info("Benh nhan da bam xac nhan nga/SOS tren thiet bi!");
            return triggerImmediateSos(device, patient, request.getLatitude(), request.getLongitude());
        }

        // TH3: Cảm biến tự động phát hiện nghi ngờ té ngã -> PENDING & Đếm ngược 25s
        FallIncident incident = fusionService.fuseIotEvent(device, patient, request);
        incident.setStatus(FallIncident.IncidentStatus.PENDING);
        incident.setCallEscalationStatus(FallIncident.CallEscalationStatus.CALL_NOT_STARTED);
        incident = incidentRepository.save(incident);

        // Kích hoạt đếm ngược 25s
        trigger25sIotVerificationWindow(incident.getId());
        return incident;
    }

    public void trigger25sIotVerificationWindow(Long incidentId) {
        log.info("[IOT DEVICE] bat dau dem nguoc {}s cho su co ID {}...", IOT_CONFIRM_TIMEOUT_SECONDS, incidentId);
        timerService.runAfter(IOT_CONFIRM_TIMEOUT_SECONDS, "IoT-25s-" + incidentId, () -> handleIotTimeout(incidentId));
    }

    private void handleIotTimeout(Long incidentId) {
        txTemplate.executeWithoutResult(tx -> incidentRepository.findById(incidentId).ifPresent(incident -> {
            if (incident.getStatus() == FallIncident.IncidentStatus.PENDING) {
                incident.setStatus(FallIncident.IncidentStatus.CONFIRMED_FALL);
                incidentRepository.save(incident);
                log.warn("[IOT 25S TIMEOUT] het 25s khong bam huy. bat dau canh bao!");
                triggerEscalationWorkflow(incident);
            }
        }));
    }

    // xác nhận chỉ đổi status, không đụng tới cuộc gọi
    @Transactional
    public void acknowledgeIncident(Long incidentId) {
        incidentRepository.findById(incidentId)
                .filter(i -> i.getStatus() == FallIncident.IncidentStatus.CONFIRMED_FALL)
                .ifPresent(i -> {
                    i.setStatus(FallIncident.IncidentStatus.ACKNOWLEDGED);
                    incidentRepository.save(i);
                    log.info("da xac nhan su co ID: {}. Cuoc goi nguoi than van tiep tuc.", incidentId);
                    runAfterCommit(() -> notificationService.publishStatusUpdate(i));
                });
    }

    private void triggerEscalationWorkflow(FallIncident incident) {
        String emailText = fusionService.buildCompositeAlertText(incident);
        String voiceText = fusionService.buildVoiceAlertText(incident);
        runAfterCommit(() -> notificationService.dispatchImmediateNotifications(incident, emailText, voiceText));
    }

    private void runAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private void cancelActiveIncident(Long patientId) {
        if (patientId == null)
            return;
        Optional<FallIncident> pendingOpt = incidentRepository.findFirstByPatientIdAndStatusOrderByIncidentTimeDesc(
                patientId, FallIncident.IncidentStatus.PENDING);

        if (pendingOpt.isPresent()) {
            FallIncident incident = pendingOpt.get();
            incident.setStatus(FallIncident.IncidentStatus.CANCELLED_BY_USER);
            incident.setCallEscalationStatus(FallIncident.CallEscalationStatus.ESCALATION_STOPPED);
            incidentRepository.save(incident);
            log.info(" [CANCELLED] da huy dem nguoc 25s!");
        }
    }

    /**
     * Đóng gói lệnh yêu cầu xác nhận trong 25s. Backend KHÔNG đẩy xuống ESP32;
     * lệnh được trả trong HTTP response, điện thoại sẽ chuyển tiếp qua BLE để bật
     * còi/rung.
     */
    public IotAlertCommand buildAlertCommand(FallIncident incident) {
        String serial = incident.getIotDevice() != null ? incident.getIotDevice().getDeviceSerial() : null;

        IotAlertCommand command = IotAlertCommand.builder()
                .command("REQUEST_CONFIRM")
                .eventId(incident.getId())
                .deviceSerial(serial)
                .timeoutSeconds(IOT_CONFIRM_TIMEOUT_SECONDS)
                .buzzer(true)
                .vibrate(true)
                .expiresAtEpochMs(Instant.now().plusSeconds(IOT_CONFIRM_TIMEOUT_SECONDS).toEpochMilli())
                .build();

        log.info("[IOT] Dong goi lenh xac nhan {}s cho thiet bi {} (eventId={}), dien thoai se chuyen tiep qua BLE.",
                IOT_CONFIRM_TIMEOUT_SECONDS, serial, incident.getId());
        return command;
    }

    private FallIncident triggerImmediateSos(IotDevice device, MonitoredSubject patient, Double lat, Double lng) {
        FallIncident incident = FallIncident.builder()
                .iotDevice(device)
                .patient(patient)
                .latitude(lat)
                .longitude(lng)
                .incidentTime(LocalDateTime.now())
                .status(FallIncident.IncidentStatus.CONFIRMED_FALL)
                .callEscalationStatus(FallIncident.CallEscalationStatus.CALL_NOT_STARTED)
                .build();

        incident = incidentRepository.save(incident);
        triggerEscalationWorkflow(incident);
        return incident;
    }

    private void saveRawSensorData(IotEventRequest request, IotDevice device) {
        try {
            String rawJson = String.format("{\"lat\": %s, \"lng\": %s, \"eventType\": \"%s\"}",
                    request.getLatitude(), request.getLongitude(), request.getEventType());

            SensorData sensorLog = SensorData.builder()
                    .iotDevice(device)
                    .accelerationX(request.getAccelX())
                    .accelerationY(request.getAccelY())
                    .accelerationZ(request.getAccelZ())
                    .gyroX(request.getGyroX())
                    .gyroY(request.getGyroY())
                    .gyroZ(request.getGyroZ())
                    .fallDetected("FALL_DETECTED".equalsIgnoreCase(request.getEventType()))
                    .fallConfidence(request.getFallConfidence())
                    .rawData(rawJson)
                    .build();

            sensorDataRepository.save(sensorLog);
        } catch (Exception e) {
            log.error("loi khi luu SensorData: ", e);
        }
    }

    private void updateDeviceStatus(IotDevice device, IotEventRequest request) {
        device.setLastPing(LocalDateTime.now());
        device.setConnectionStatus(IotDevice.ConnectionStatus.online);
        if (request.getBatteryLevel() != null) {
            device.setBatteryLevel(request.getBatteryLevel());
        }
        iotDeviceRepository.save(device);
    }

    private void saveCameraRawHistory(CameraWebhookRequest request) {
        try {
            CameraWebhookRequest.PersonData person = request.getPerson();
            CameraWebhookRequest.BoundingBox bbox = (person != null) ? person.getBoundingBox() : null;

            CameraHistory history = CameraHistory.builder()
                    .eventId(request.getEventId())
                    .cameraCode(request.getCameraCode())
                    .eventType(request.getEventType())
                    .severity(request.getSeverity())
                    .trackId(person != null ? person.getTrackId() : null)
                    .bodyAngle(person != null ? person.getBodyAngle() : null)
                    .aspectRatio(person != null ? person.getAspectRatio() : null)
                    .bboxX1(bbox != null ? bbox.getX1() : null)
                    .bboxY1(bbox != null ? bbox.getY1() : null)
                    .bboxX2(bbox != null ? bbox.getX2() : null)
                    .bboxY2(bbox != null ? bbox.getY2() : null)
                    .snapshotBase64(request.getSnapshotBase64())
                    .cameraTimestamp(LocalDateTime.now())
                    .build();

            cameraHistoryRepository.save(history);
        } catch (Exception e) {
            log.error("loi khi luu camera_history: ", e);
        }
    }
}