package com.tomatolive.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.lettuce.core.ClientOptions;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.actuate.autoconfigure.data.redis.RedisHealthContributorAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisKeyValueAdapter;

class RedisConfigurationTest {

    private static final String TEST_PASSWORD = "test-only-redis-secret-password";

    @Test
    void registersSingleLettuceConnectionFactoryWithConfiguredHostPortDatabaseAndTimeout() {
        contextRunner()
                .withPropertyValues(
                        "tomato.redis.host=198.51.100.10",
                        "tomato.redis.port=6380",
                        "tomato.redis.database=3",
                        "tomato.redis.timeout-seconds=7")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(RedisConnectionFactory.class);
                    assertThat(context).hasSingleBean(LettuceConnectionFactory.class);
                    LettuceConnectionFactory factory = context.getBean(LettuceConnectionFactory.class);
                    assertThat(factory.getHostName()).isEqualTo("198.51.100.10");
                    assertThat(factory.getPort()).isEqualTo(6380);
                    assertThat(factory.getDatabase()).isEqualTo(3);
                    assertThat(factory.getTimeout()).isEqualTo(Duration.ofSeconds(7).toMillis());
                    LettuceClientConfiguration clientConfig = factory.getClientConfiguration();
                    assertThat(clientConfig.getCommandTimeout()).isEqualTo(Duration.ofSeconds(7));
                    Optional<ClientOptions> clientOptions = clientConfig.getClientOptions();
                    assertThat(clientOptions).isPresent();
                    assertThat(clientOptions.get().getSocketOptions().getConnectTimeout())
                            .isEqualTo(Duration.ofSeconds(7));
                });
    }

    @Test
    void propagatesOptionalPasswordWhenConfigured() {
        contextRunner()
                .withPropertyValues(
                        "tomato.redis.host=127.0.0.1",
                        "tomato.redis.port=6379",
                        "tomato.redis.database=0",
                        "tomato.redis.timeout-seconds=5",
                        "tomato.redis.password=" + TEST_PASSWORD)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    LettuceConnectionFactory factory = context.getBean(LettuceConnectionFactory.class);
                    RedisStandaloneConfiguration standalone = factory.getStandaloneConfiguration();
                    RedisPassword redisPassword = standalone.getPassword();
                    assertThat(redisPassword.isPresent()).isTrue();
                    assertThat(Arrays.equals(redisPassword.get(), TEST_PASSWORD.toCharArray())).isTrue();
                    assertThat(context.getBean(RedisProperties.class).toString())
                            .contains("password=[REDACTED]")
                            .doesNotContain(TEST_PASSWORD);
                    assertThat(redisPassword.toString()).doesNotContain(TEST_PASSWORD);
                });
    }

    @Test
    void keepsConnectionFactoryAndHealthContributorWhenRedisRepositoriesAreDisabled() {
        contextRunner()
                .withConfiguration(AutoConfigurations.of(
                        RedisRepositoriesAutoConfiguration.class,
                        RedisHealthContributorAutoConfiguration.class))
                .withPropertyValues(
                        "spring.data.redis.repositories.enabled=false",
                        "tomato.redis.host=198.51.100.10",
                        "tomato.redis.port=6380",
                        "tomato.redis.database=0",
                        "tomato.redis.timeout-seconds=5")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(RedisConnectionFactory.class);
                    assertThat(context).hasBean("redisHealthContributor");
                    assertThat(context).doesNotHaveBean(RedisKeyValueAdapter.class);
                });
    }

    @Test
    void omitsPasswordAuthenticationWhenPasswordIsAbsent() {
        contextRunner()
                .withPropertyValues(
                        "tomato.redis.host=127.0.0.1",
                        "tomato.redis.port=6379",
                        "tomato.redis.database=0",
                        "tomato.redis.timeout-seconds=5")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    LettuceConnectionFactory factory = context.getBean(LettuceConnectionFactory.class);
                    RedisStandaloneConfiguration standalone = factory.getStandaloneConfiguration();
                    assertThat(standalone.getPassword().isPresent()).isFalse();
                });
    }

    @Test
    void omitsPasswordAuthenticationWhenPasswordIsBlank() {
        contextRunner()
                .withPropertyValues(
                        "tomato.redis.host=127.0.0.1",
                        "tomato.redis.port=6379",
                        "tomato.redis.database=0",
                        "tomato.redis.timeout-seconds=5",
                        "tomato.redis.password=   ")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    LettuceConnectionFactory factory = context.getBean(LettuceConnectionFactory.class);
                    RedisStandaloneConfiguration standalone = factory.getStandaloneConfiguration();
                    assertThat(standalone.getPassword().isPresent()).isFalse();
                });
    }

    @Test
    void failsStartupWithoutConnectionFactoryWhenHostIsBlank() {
        contextRunner()
                .withPropertyValues(
                        "tomato.redis.host=   ",
                        "tomato.redis.port=6379",
                        "tomato.redis.database=0",
                        "tomato.redis.timeout-seconds=5",
                        "tomato.redis.password=" + TEST_PASSWORD)
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("host")
                        .hasMessageNotContaining(TEST_PASSWORD));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 65536})
    void failsStartupWithoutConnectionFactoryWhenPortIsOutOfRange(int invalidPort) {
        contextRunner()
                .withPropertyValues(
                        "tomato.redis.host=127.0.0.1",
                        "tomato.redis.port=" + invalidPort,
                        "tomato.redis.database=0",
                        "tomato.redis.timeout-seconds=5",
                        "tomato.redis.password=" + TEST_PASSWORD)
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("port")
                        .hasMessageNotContaining(TEST_PASSWORD));
    }

    @Test
    void failsStartupWithoutConnectionFactoryWhenTimeoutIsNotPositive() {
        contextRunner()
                .withPropertyValues(
                        "tomato.redis.host=127.0.0.1",
                        "tomato.redis.port=6379",
                        "tomato.redis.database=0",
                        "tomato.redis.timeout-seconds=0",
                        "tomato.redis.password=" + TEST_PASSWORD)
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseInstanceOf(BindValidationException.class)
                        .rootCause()
                        .hasMessageContaining("timeoutSeconds")
                        .hasMessageNotContaining(TEST_PASSWORD));
    }

    private ApplicationContextRunner contextRunner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(BaseTestConfig.class, RedisConfiguration.class);
    }

    @Configuration
    @EnableConfigurationProperties(RedisProperties.class)
    static class BaseTestConfig {
    }
}
