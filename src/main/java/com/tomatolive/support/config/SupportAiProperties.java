package com.tomatolive.support.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "tomato.support")
public record SupportAiProperties(
        String apiKey,
        String baseUrl,
        String model,
        int timeoutSeconds) {

    public boolean isConfigured() {
        return apiKey != null
                && !apiKey.isBlank()
                && baseUrl != null
                && !baseUrl.isBlank()
                && model != null
                && !model.isBlank()
                && timeoutSeconds > 0;
    }

    @Override
    public String toString() {
        return "SupportAiProperties[apiKey=[REDACTED]"
                + ", baseUrl=" + baseUrl
                + ", model=" + model
                + ", timeoutSeconds=" + timeoutSeconds + "]";
    }
}
