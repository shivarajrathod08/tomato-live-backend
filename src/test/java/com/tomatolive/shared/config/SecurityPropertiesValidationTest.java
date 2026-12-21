package com.tomatolive.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class SecurityPropertiesValidationTest {

    private static final String VALID_SECRET = "0123456789abcdef0123456789abcdef";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(TestConfig.class);

    @Test
    void startsWhenJwtSecretAndExpirationAreValid() {
        contextRunner
                .withPropertyValues(
                        "tomato.security.jwt-secret=" + VALID_SECRET,
                        "tomato.security.jwt-expiration-seconds=3600")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    SecurityProperties properties = context.getBean(SecurityProperties.class);
                    assertThat(properties.jwtSecret()).isEqualTo(VALID_SECRET);
                    assertThat(properties.jwtExpirationSeconds()).isEqualTo(3600L);
                });
    }

    @Test
    void failsStartupWhenJwtSecretIsMissing() {
        contextRunner
                .withPropertyValues("tomato.security.jwt-expiration-seconds=3600")
                .run(context -> assertThat(context).hasFailed());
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
    void failsStartupWhenJwtSecretIsShorterThan32Bytes() {
        contextRunner
                .withPropertyValues(
                        "tomato.security.jwt-secret=too-short-secret",
                        "tomato.security.jwt-expiration-seconds=3600")
                .run(context -> assertThat(context).hasFailed());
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
