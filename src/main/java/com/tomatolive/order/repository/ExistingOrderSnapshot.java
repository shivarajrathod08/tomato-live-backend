package com.tomatolive.order.repository;

import java.util.UUID;

public record ExistingOrderSnapshot(
        UUID id,
        String requestFingerprint,
        String responseSnapshot) {
}
