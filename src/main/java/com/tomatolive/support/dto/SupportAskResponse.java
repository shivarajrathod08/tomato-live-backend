package com.tomatolive.support.dto;

import java.util.List;
import java.util.UUID;

public record SupportAskResponse(
        UUID orderId,
        String answer,
        DelayReason delayReason,
        List<String> evidence,
        boolean etaAvailable,
        Integer etaMinutes) {
}
