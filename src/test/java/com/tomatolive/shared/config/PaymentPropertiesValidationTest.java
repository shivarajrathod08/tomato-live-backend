package com.tomatolive.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class PaymentPropertiesValidationTest {

    private static final String TEST_WEBHOOK_SECRET = "test-webhook-secret-value";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(TestConfig.class);

    @Test
    void startsWhenWebhookSecretAndToleranceAreValidAndRedactsToString() {
        contextRunner
                .withPropertyValues(
                        "tomato.payment.webhook-secret=" + TEST_WEBHOOK_SECRET,
                        "tomato.payment.webhook-tolerance-seconds=300")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    PaymentProperties properties = context.getBean(PaymentProperties.class);
                    assertThat(properties.webhookSecret()).isEqualTo(TEST_WEBHOOK_SECRET);
                    assertThat(properties.webhookToleranceSeconds()).isEqualTo(300L);
                    assertThat(properties.toString()).doesNotContain(TEST_WEBHOOK_SECRET);
                    assertThat(properties.toString()).contains("[REDACTED]");
                });
    }

    @Test
    void failsStartupWhenWebhookSecretIsMissing() {
        contextRunner
                .withPropertyValues("tomato.payment.webhook-tolerance-seconds=300")
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("webhookSecret"));
    }

    @Test
    void failsStartupWhenWebhookSecretIsBlank() {
        contextRunner
                .withPropertyValues(
                        "tomato.payment.webhook-secret=   ",
                        "tomato.payment.webhook-tolerance-seconds=300")
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("webhookSecret"));
    }

    @Test
    void failsStartupWhenWebhookToleranceIsMissing() {
        contextRunner
                .withPropertyValues("tomato.payment.webhook-secret=" + TEST_WEBHOOK_SECRET)
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("webhookToleranceSeconds")
                        .hasMessageNotContaining(TEST_WEBHOOK_SECRET));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-5"})
    void failsStartupWhenWebhookToleranceIsNotPositive(String toleranceSeconds) {
        contextRunner
                .withPropertyValues(
                        "tomato.payment.webhook-secret=" + TEST_WEBHOOK_SECRET,
                        "tomato.payment.webhook-tolerance-seconds=" + toleranceSeconds)
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("webhookToleranceSeconds")
                        .hasMessageNotContaining(TEST_WEBHOOK_SECRET));
    }

    @Configuration
    @EnableConfigurationProperties(PaymentProperties.class)
    static class TestConfig {
    }
}
