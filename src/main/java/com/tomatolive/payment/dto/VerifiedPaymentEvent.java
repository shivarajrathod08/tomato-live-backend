package com.tomatolive.payment.dto;

import java.math.BigDecimal;
import java.util.UUID;

public record VerifiedPaymentEvent(
        String eventId,
        String eventType,
        UUID orderId,
        String providerReference,
        BigDecimal amount,
        String currency) {
}
