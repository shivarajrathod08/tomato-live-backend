package com.tomatolive.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.Location;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

class FlywayAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(FlywayAutoConfiguration.class))
            .withUserConfiguration(TestConfig.class)
            .withPropertyValues(
                    "tomato.database.url=jdbc:postgresql://localhost:5432/tomatolive",
                    "tomato.database.username=test-db-user",
                    "tomato.database.password=test-only-db-password");

    @Test
    void registersFlywayWithStrictVersionedMigrationDefaultsFromApplicationYml() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(Flyway.class);

            Flyway flyway = context.getBean(Flyway.class);
            var configuration = flyway.getConfiguration();

            assertThat(configuration.getDataSource()).isSameAs(context.getBean(DataSource.class));
            assertThat(Arrays.stream(configuration.getLocations())
                    .map(Location::getDescriptor)
                    .toList()).containsExactly("classpath:db/migration");
            assertThat(configuration.isValidateOnMigrate()).isTrue();
            assertThat(configuration.isCleanDisabled()).isTrue();
            assertThat(configuration.isBaselineOnMigrate()).isFalse();
            assertThat(configuration.isOutOfOrder()).isFalse();
        });
    }

    @Configuration
    @EnableConfigurationProperties(DatabaseProperties.class)
    @Import(DatabaseConfiguration.class)
    static class TestConfig {

        @Bean
        FlywayMigrationStrategy noOpMigrationStrategy() {
            return flyway -> {
            };
        }
    }
}
