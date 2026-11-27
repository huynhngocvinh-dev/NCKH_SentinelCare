package com.backend.SentinelCare.dto;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class IotAlertCommand {
    private String command; // "REQUEST_CONFIRM"
    private Long eventId; //  incidentId
    private String deviceSerial;
    private int timeoutSeconds; // 25
    private boolean buzzer;
    private boolean vibrate;
    private long expiresAtEpochMs; // mốc hết hạn, để điện thoại đếm ngược khớp server
}