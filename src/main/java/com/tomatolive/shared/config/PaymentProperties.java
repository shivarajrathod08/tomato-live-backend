package com.tomatolive.shared.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "tomato.payment")
public record PaymentProperties(
        @NotBlank(message = "Webhook secret must not be blank.")
        String webhookSecret,
        @Positive(message = "Webhook tolerance seconds must be positive.")
        long webhookToleranceSeconds) {

    @Override
    public String toString() {
        return "PaymentProperties[webhookSecret=[REDACTED], webhookToleranceSeconds="
                + webhookToleranceSeconds + "]";
    }
}
