package com.tomatolive.shared.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "tomato.redis")
public record RedisProperties(
        @NotBlank(message = "Redis host must not be blank.")
        String host,
        @Min(value = 1, message = "Redis port must be between 1 and 65535.")
        @Max(value = 65535, message = "Redis port must be between 1 and 65535.")
        int port,
        @Min(value = 0, message = "Redis database index must not be negative.")
        int database,
        @Positive(message = "Redis timeout seconds must be positive.")
        long timeoutSeconds,
        String password) {

    @Override
    public String toString() {
        return "RedisProperties[host=" + host
                + ", port=" + port
                + ", database=" + database
                + ", timeoutSeconds=" + timeoutSeconds
                + ", password=[REDACTED]]";
    }
}
