package com.tomatolive.auth.dto;

import java.util.UUID;

public record RegisterCustomerResponse(
        UUID userId,
        UUID customerId,
        String name,
        String email,
        String role) {
}
