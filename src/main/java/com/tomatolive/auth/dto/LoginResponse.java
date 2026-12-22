package com.tomatolive.auth.dto;

public record LoginResponse(
        String accessToken,
        String tokenType,
        long expiresIn) {
}
