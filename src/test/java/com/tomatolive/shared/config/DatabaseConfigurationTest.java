package com.tomatolive.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

class DatabaseConfigurationTest {

    private static final String VALID_URL = "jdbc:postgresql://localhost:5432/tomatolive";
    private static final String TEST_USERNAME = "test-db-user";
    private static final String TEST_PASSWORD = "test-only-db-password";

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(TestConfig.class);

    @Test
    void registersSingleDataSourceBeanWhenDatabasePropertiesAreValid() {
        contextRunner
                .withPropertyValues(
                        "tomato.database.url=" + VALID_URL,
                        "tomato.database.username=" + TEST_USERNAME,
                        "tomato.database.password=" + TEST_PASSWORD)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(DataSource.class);
                });
    }

    @Test
    void failsStartupWithoutDataSourceWhenDatabaseUrlIsNotPostgres() {
        contextRunner
                .withPropertyValues(
                        "tomato.database.url=jdbc:h2:mem:tomatolive",
                        "tomato.database.username=" + TEST_USERNAME,
                        "tomato.database.password=" + TEST_PASSWORD)
                .run(context -> {
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(BindValidationException.class)
                            .rootCause()
                            .hasMessageContaining("Database URL must start with jdbc:postgresql://")
                            .hasMessageNotContaining(TEST_PASSWORD);
                    assertThat(context).doesNotHaveBean(DataSource.class);
                });
    }

    @Test
    void failsStartupWithoutDataSourceWhenDatabasePasswordIsMissing() {
        contextRunner
                .withPropertyValues(
                        "tomato.database.url=" + VALID_URL,
                        "tomato.database.username=" + TEST_USERNAME)
                .run(context -> {
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(BindValidationException.class)
                            .rootCause()
                            .hasMessageContaining("password");
                    assertThat(context).doesNotHaveBean(DataSource.class);
                });
    }

    @Configuration
    @EnableConfigurationProperties(DatabaseProperties.class)
    @Import(DatabaseConfiguration.class)
    static class TestConfig {
    }
}
