package com.tomatolive.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class DatabasePropertiesValidationTest {

    private static final String VALID_URL = "jdbc:postgresql://localhost:5432/tomatolive";
    private static final String TEST_USERNAME = "test-db-user";
    private static final String TEST_PASSWORD = "test-only-db-password";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(TestConfig.class);

    @Test
    void startsWhenPostgresConfigurationIsValidAndRedactsPasswordInToString() {
        contextRunner
                .withPropertyValues(
                        "tomato.database.url=" + VALID_URL,
                        "tomato.database.username=" + TEST_USERNAME,
                        "tomato.database.password=" + TEST_PASSWORD)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    DatabaseProperties properties = context.getBean(DatabaseProperties.class);
                    assertThat(properties.url()).isEqualTo(VALID_URL);
                    assertThat(properties.username()).isEqualTo(TEST_USERNAME);
                    assertThat(properties.password()).isEqualTo(TEST_PASSWORD);
                    assertThat(properties.toString()).doesNotContain(TEST_PASSWORD);
                    assertThat(properties.toString()).contains("[REDACTED]");
                });
    }

    @Test
    void failsStartupWhenUrlIsMissing() {
        contextRunner
                .withPropertyValues(
                        "tomato.database.username=" + TEST_USERNAME,
                        "tomato.database.password=" + TEST_PASSWORD)
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("url")
                        .hasMessageContaining("Database URL must not be blank.")
                        .hasMessageNotContaining("Database URL must start with jdbc:postgresql://")
                        .hasMessageNotContaining(TEST_PASSWORD));
    }

    @Test
    void failsStartupWhenUrlIsBlank() {
        contextRunner
                .withPropertyValues(
                        "tomato.database.url=   ",
                        "tomato.database.username=" + TEST_USERNAME,
                        "tomato.database.password=" + TEST_PASSWORD)
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("url")
                        .hasMessageContaining("Database URL must not be blank.")
                        .hasMessageNotContaining("Database URL must start with jdbc:postgresql://")
                        .hasMessageNotContaining(TEST_PASSWORD));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc:h2:mem:tomatolive",
            "jdbc:mysql://localhost:3306/tomatolive",
            "postgres://localhost:5432/tomatolive"
    })
    void failsStartupWhenUrlIsNotPostgresJdbc(String invalidUrl) {
        contextRunner
                .withPropertyValues(
                        "tomato.database.url=" + invalidUrl,
                        "tomato.database.username=" + TEST_USERNAME,
                        "tomato.database.password=" + TEST_PASSWORD)
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("Database URL must start with jdbc:postgresql://")
                        .hasMessageNotContaining(TEST_PASSWORD));
    }

    @Test
    void failsStartupWhenUsernameIsMissing() {
        contextRunner
                .withPropertyValues(
                        "tomato.database.url=" + VALID_URL,
                        "tomato.database.password=" + TEST_PASSWORD)
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("username")
                        .hasMessageNotContaining(TEST_PASSWORD));
    }

    @Test
    void failsStartupWhenUsernameIsBlank() {
        contextRunner
                .withPropertyValues(
                        "tomato.database.url=" + VALID_URL,
                        "tomato.database.username=   ",
                        "tomato.database.password=" + TEST_PASSWORD)
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("username")
                        .hasMessageNotContaining(TEST_PASSWORD));
    }

    @Test
    void failsStartupWhenPasswordIsMissing() {
        contextRunner
                .withPropertyValues(
                        "tomato.database.url=" + VALID_URL,
                        "tomato.database.username=" + TEST_USERNAME)
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("password"));
    }

    @Test
    void failsStartupWhenPasswordIsBlank() {
        contextRunner
                .withPropertyValues(
                        "tomato.database.url=" + VALID_URL,
                        "tomato.database.username=" + TEST_USERNAME,
                        "tomato.database.password=   ")
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("password"));
    }

    @Configuration
    @EnableConfigurationProperties(DatabaseProperties.class)
    static class TestConfig {
    }
}
