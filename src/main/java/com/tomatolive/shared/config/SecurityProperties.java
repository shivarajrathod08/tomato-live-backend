package com.tomatolive.shared.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import java.nio.charset.StandardCharsets;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "tomato.security")
public record SecurityProperties(
        @NotBlank(message = "JWT secret must not be blank.")
        String jwtSecret,
        @Positive(message = "JWT expiration seconds must be positive.")
        long jwtExpirationSeconds) {

    private static final int MIN_JWT_SECRET_BYTES = 32;

    @AssertTrue(message = "JWT secret must be at least 32 UTF-8 bytes.")
    public boolean isJwtSecretLongEnough() {
        if (jwtSecret == null || jwtSecret.isBlank()) {
            return true;
        }
        return jwtSecret.getBytes(StandardCharsets.UTF_8).length >= MIN_JWT_SECRET_BYTES;
    }

    @Override
    public String toString() {
        return "SecurityProperties[jwtSecret=[REDACTED], jwtExpirationSeconds="
                + jwtExpirationSeconds + "]";
    }
}
