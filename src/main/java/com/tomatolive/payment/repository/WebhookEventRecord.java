package com.tomatolive.payment.repository;

import java.util.UUID;

public record WebhookEventRecord(
        UUID id,
        String payloadSha256,
        String outcome) {
}
