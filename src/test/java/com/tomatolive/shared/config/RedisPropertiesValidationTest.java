package com.tomatolive.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class RedisPropertiesValidationTest {

    private static final String VALID_HOST = "localhost";
    private static final String VALID_PORT = "6379";
    private static final String VALID_DATABASE = "2";
    private static final String VALID_TIMEOUT_SECONDS = "5";
    private static final String TEST_PASSWORD = "test-only-redis-password-secret";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(TestConfig.class)
            .withPropertyValues(
                    "tomato.security.jwt-secret=test-only-jwt-secret-value-at-least-32-bytes",
                    "tomato.security.jwt-expiration-seconds=3600",
                    "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                    "tomato.payment.webhook-tolerance-seconds=300",
                    "tomato.database.url=jdbc:postgresql://localhost:5432/tomatolive",
                    "tomato.database.username=test-db-user",
                    "tomato.database.password=test-only-db-password");

    @Test
    void startsWhenRedisConfigurationIsValidWithPasswordAndRedactsPassword() {
        runWithProperties(
                context -> {
                    assertThat(context).hasNotFailed();
                    RedisProperties properties = context.getBean(RedisProperties.class);
                    assertThat(properties.host()).isEqualTo(VALID_HOST);
                    assertThat(properties.port()).isEqualTo(6379);
                    assertThat(properties.database()).isEqualTo(2);
                    assertThat(properties.timeoutSeconds()).isEqualTo(5L);
                    assertThat(properties.password()).isEqualTo(TEST_PASSWORD);
                    assertThat(properties.toString()).doesNotContain(TEST_PASSWORD);
                    assertThat(properties.toString()).contains("password=[REDACTED]");
                },
                "tomato.redis.host=" + VALID_HOST,
                "tomato.redis.port=" + VALID_PORT,
                "tomato.redis.database=" + VALID_DATABASE,
                "tomato.redis.timeout-seconds=" + VALID_TIMEOUT_SECONDS,
                "tomato.redis.password=" + TEST_PASSWORD);
    }

    @Test
    void startsWhenOptionalPasswordIsOmitted() {
        runWithProperties(
                context -> {
                    assertThat(context).hasNotFailed();
                    RedisProperties properties = context.getBean(RedisProperties.class);
                    assertThat(properties.host()).isEqualTo(VALID_HOST);
                    assertThat(properties.port()).isEqualTo(6379);
                    assertThat(properties.database()).isEqualTo(0);
                    assertThat(properties.timeoutSeconds()).isEqualTo(5L);
                    assertThat(properties.password()).isNull();
                    assertThat(properties.toString()).contains("password=[REDACTED]");
                },
                "tomato.redis.host=" + VALID_HOST,
                "tomato.redis.port=" + VALID_PORT,
                "tomato.redis.timeout-seconds=" + VALID_TIMEOUT_SECONDS);
    }

    @Test
    void startsWhenOptionalPasswordIsBlank() {
        runWithProperties(
                context -> {
                    assertThat(context).hasNotFailed();
                    RedisProperties properties = context.getBean(RedisProperties.class);
                    assertThat(properties.password()).isNotNull().isBlank();
                    assertThat(properties.toString()).contains("password=[REDACTED]");
                },
                "tomato.redis.host=" + VALID_HOST,
                "tomato.redis.port=" + VALID_PORT,
                "tomato.redis.database=" + VALID_DATABASE,
                "tomato.redis.timeout-seconds=" + VALID_TIMEOUT_SECONDS,
                "tomato.redis.password=   ");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 65535})
    void startsAtValidPortBoundaries(int port) {
        runWithProperties(
                context -> {
                    assertThat(context).hasNotFailed();
                    RedisProperties properties = context.getBean(RedisProperties.class);
                    assertThat(properties.port()).isEqualTo(port);
                },
                "tomato.redis.host=" + VALID_HOST,
                "tomato.redis.port=" + port,
                "tomato.redis.database=" + VALID_DATABASE,
                "tomato.redis.timeout-seconds=" + VALID_TIMEOUT_SECONDS);
    }

    @Test
    void failsStartupWhenHostIsMissing() {
        runExpectingValidationFailure(
                "host",
                "tomato.redis.port=" + VALID_PORT,
                "tomato.redis.database=" + VALID_DATABASE,
                "tomato.redis.timeout-seconds=" + VALID_TIMEOUT_SECONDS,
                "tomato.redis.password=" + TEST_PASSWORD);
    }

    @Test
    void failsStartupWhenHostIsBlank() {
        runExpectingValidationFailure(
                "host",
                "tomato.redis.host=   ",
                "tomato.redis.port=" + VALID_PORT,
                "tomato.redis.database=" + VALID_DATABASE,
                "tomato.redis.timeout-seconds=" + VALID_TIMEOUT_SECONDS,
                "tomato.redis.password=" + TEST_PASSWORD);
    }

    @Test
    void failsStartupWhenPortIsMissing() {
        runExpectingValidationFailure(
                "port",
                "tomato.redis.host=" + VALID_HOST,
                "tomato.redis.database=" + VALID_DATABASE,
                "tomato.redis.timeout-seconds=" + VALID_TIMEOUT_SECONDS,
                "tomato.redis.password=" + TEST_PASSWORD);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 65536, 100000})
    void failsStartupWhenPortIsOutOfRange(int invalidPort) {
        runExpectingValidationFailure(
                "port",
                "tomato.redis.host=" + VALID_HOST,
                "tomato.redis.port=" + invalidPort,
                "tomato.redis.database=" + VALID_DATABASE,
                "tomato.redis.timeout-seconds=" + VALID_TIMEOUT_SECONDS,
                "tomato.redis.password=" + TEST_PASSWORD);
    }

    @Test
    void failsStartupWhenDatabaseIndexIsNegative() {
        runExpectingValidationFailure(
                "database",
                "tomato.redis.host=" + VALID_HOST,
                "tomato.redis.port=" + VALID_PORT,
                "tomato.redis.database=-1",
                "tomato.redis.timeout-seconds=" + VALID_TIMEOUT_SECONDS,
                "tomato.redis.password=" + TEST_PASSWORD);
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -5L})
    void failsStartupWhenTimeoutSecondsIsNotPositive(long invalidTimeout) {
        runExpectingValidationFailure(
                "timeoutSeconds",
                "tomato.redis.host=" + VALID_HOST,
                "tomato.redis.port=" + VALID_PORT,
                "tomato.redis.database=" + VALID_DATABASE,
                "tomato.redis.timeout-seconds=" + invalidTimeout,
                "tomato.redis.password=" + TEST_PASSWORD);
    }

    @Test
    void failsStartupWhenTimeoutSecondsIsMissing() {
        runExpectingValidationFailure(
                "timeoutSeconds",
                "tomato.redis.host=" + VALID_HOST,
                "tomato.redis.port=" + VALID_PORT,
                "tomato.redis.database=" + VALID_DATABASE,
                "tomato.redis.password=" + TEST_PASSWORD);
    }

    private void runExpectingValidationFailure(
            String expectedProperty,
            String... properties) {
        runWithProperties(
                context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining(expectedProperty)
                        .hasMessageNotContaining(TEST_PASSWORD),
                properties);
    }

    private void runWithProperties(
            Consumer<AssertableApplicationContext> assertions,
            String... properties) {
        contextRunner
                .withPropertyValues(properties)
                .run(assertions::accept);
    }

    @Configuration
    @ConfigurationPropertiesScan("com.tomatolive.shared.config")
    static class TestConfig {
    }
}
