package com.tomatolive.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class SecurityPropertiesValidationTest {

    private static final String VALID_SECRET = "0123456789abcdef0123456789abcdef";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(TestConfig.class);

    @Test
    void startsWhenJwtSecretIsExactly32Utf8BytesAndRedactsToString() {
        contextRunner
                .withPropertyValues(
                        "tomato.security.jwt-secret=" + VALID_SECRET,
                        "tomato.security.jwt-expiration-seconds=3600")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    SecurityProperties properties = context.getBean(SecurityProperties.class);
                    assertThat(properties.jwtSecret()).isEqualTo(VALID_SECRET);
                    assertThat(properties.jwtExpirationSeconds()).isEqualTo(3600L);
                    assertThat(properties.toString()).doesNotContain(VALID_SECRET);
                    assertThat(properties.toString()).contains("[REDACTED]");
                });
    }

    @Test
    void startsWhenMultibyteJwtSecretIsExactly32Utf8Bytes() {
        String multibyteSecret = "é".repeat(16);

        contextRunner
                .withPropertyValues(
                        "tomato.security.jwt-secret=" + multibyteSecret,
                        "tomato.security.jwt-expiration-seconds=3600")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    SecurityProperties properties = context.getBean(SecurityProperties.class);
                    assertThat(properties.jwtSecret()).isEqualTo(multibyteSecret);
                });
    }

    @Test
    void failsStartupWhenJwtSecretIsMissing() {
        contextRunner
                .withPropertyValues("tomato.security.jwt-expiration-seconds=3600")
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("jwtSecret")
                        .hasMessageContaining("JWT secret must not be blank.")
                        .hasMessageNotContaining("JWT secret must be at least 32 UTF-8 bytes."));
    }

    @Test
    void failsStartupWhenJwtSecretIsBlank() {
        contextRunner
                .withPropertyValues(
                        "tomato.security.jwt-secret=                                ",
                        "tomato.security.jwt-expiration-seconds=3600")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void failsStartupWhenJwtSecretIs31BytesWithoutLeakingSecret() {
        String shortSecret = "0123456789abcdef0123456789abcde";

        contextRunner
                .withPropertyValues(
                        "tomato.security.jwt-secret=" + shortSecret,
                        "tomato.security.jwt-expiration-seconds=3600")
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("JWT secret must be at least 32 UTF-8 bytes.")
                        .hasMessageNotContaining(shortSecret));
    }

    @Test
    void failsStartupWhenMultibyteJwtSecretIsBelow32Utf8BytesWithoutLeakingSecret() {
        String shortMultibyteSecret = "é".repeat(15);

        contextRunner
                .withPropertyValues(
                        "tomato.security.jwt-secret=" + shortMultibyteSecret,
                        "tomato.security.jwt-expiration-seconds=3600")
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("JWT secret must be at least 32 UTF-8 bytes.")
                        .hasMessageNotContaining(shortMultibyteSecret));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1"})
    void failsStartupWhenJwtExpirationIsNotPositive(String expirationSeconds) {
        contextRunner
                .withPropertyValues(
                        "tomato.security.jwt-secret=" + VALID_SECRET,
                        "tomato.security.jwt-expiration-seconds=" + expirationSeconds)
                .run(context -> assertThat(context).hasFailed());
    }

    @Configuration
    @EnableConfigurationProperties(SecurityProperties.class)
    static class TestConfig {
    }
}
