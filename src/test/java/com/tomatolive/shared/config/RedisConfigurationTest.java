package com.tomatolive.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class RedisConfigurationTest {

    private static final String REDIS_CONFIG_CLASS_NAME =
            "com.tomatolive.shared.config.RedisConfiguration";
    private static final String REDIS_FACTORY_CLASS_NAME =
            "org.springframework.data.redis.connection.RedisConnectionFactory";
    private static final String LETTUCE_FACTORY_CLASS_NAME =
            "org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory";
    private static final String TEST_PASSWORD = "test-only-redis-secret-password";

    @Test
    void registersSingleLettuceConnectionFactoryWithConfiguredHostPortDatabaseAndTimeout() {
        Class<?> configClass = requireClass(REDIS_CONFIG_CLASS_NAME, "RedisConfiguration is not implemented yet.");
        Class<?> redisFactoryClass = requireClass(REDIS_FACTORY_CLASS_NAME, "Spring Data Redis dependency is not added yet.");
        Class<?> factoryClass = requireClass(LETTUCE_FACTORY_CLASS_NAME, "Spring Data Redis dependency is not added yet.");

        contextRunner(configClass)
                .withPropertyValues(
                        "tomato.redis.host=198.51.100.10",
                        "tomato.redis.port=6380",
                        "tomato.redis.database=3",
                        "tomato.redis.timeout-seconds=7")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(redisFactoryClass);
                    assertThat(context).hasSingleBean(factoryClass);
                    Object factory = context.getBean(factoryClass);
                    assertThat(invokeNoArg(factory, "getHostName")).isEqualTo("198.51.100.10");
                    assertThat(invokeNoArg(factory, "getPort")).isEqualTo(6380);
                    assertThat(invokeNoArg(factory, "getDatabase")).isEqualTo(3);
                    assertThat(invokeNoArg(factory, "getTimeout")).isEqualTo(Duration.ofSeconds(7).toMillis());
                    Object clientConfig = invokeNoArg(factory, "getClientConfiguration");
                    assertThat(invokeNoArg(clientConfig, "getCommandTimeout")).isEqualTo(Duration.ofSeconds(7));
                    Optional<?> clientOptions = (Optional<?>) invokeNoArg(clientConfig, "getClientOptions");
                    assertThat(clientOptions).isPresent();
                    Object socketOptions = invokeNoArg(clientOptions.get(), "getSocketOptions");
                    assertThat(invokeNoArg(socketOptions, "getConnectTimeout")).isEqualTo(Duration.ofSeconds(7));
                });
    }

    @Test
    void propagatesOptionalPasswordWhenConfigured() {
        Class<?> configClass = requireClass(REDIS_CONFIG_CLASS_NAME, "RedisConfiguration is not implemented yet.");
        Class<?> factoryClass = requireClass(LETTUCE_FACTORY_CLASS_NAME, "Spring Data Redis dependency is not added yet.");

        contextRunner(configClass)
                .withPropertyValues(
                        "tomato.redis.host=127.0.0.1",
                        "tomato.redis.port=6379",
                        "tomato.redis.database=0",
                        "tomato.redis.timeout-seconds=5",
                        "tomato.redis.password=" + TEST_PASSWORD)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    Object factory = context.getBean(factoryClass);
                    Object standalone = invokeNoArg(factory, "getStandaloneConfiguration");
                    Object redisPassword = invokeNoArg(standalone, "getPassword");
                    assertThat(invokeNoArg(redisPassword, "isPresent")).isEqualTo(true);
                    char[] passwordChars = (char[]) invokeNoArg(redisPassword, "get");
                    assertThat(Arrays.equals(passwordChars, TEST_PASSWORD.toCharArray())).isTrue();
                    assertThat(context.getBean(RedisProperties.class).toString())
                            .contains("password=[REDACTED]")
                            .doesNotContain(TEST_PASSWORD);
                });
    }

    @Test
    void omitsPasswordAuthenticationWhenPasswordIsAbsent() {
        Class<?> configClass = requireClass(REDIS_CONFIG_CLASS_NAME, "RedisConfiguration is not implemented yet.");
        Class<?> factoryClass = requireClass(LETTUCE_FACTORY_CLASS_NAME, "Spring Data Redis dependency is not added yet.");

        contextRunner(configClass)
                .withPropertyValues(
                        "tomato.redis.host=127.0.0.1",
                        "tomato.redis.port=6379",
                        "tomato.redis.database=0",
                        "tomato.redis.timeout-seconds=5")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    Object factory = context.getBean(factoryClass);
                    Object standalone = invokeNoArg(factory, "getStandaloneConfiguration");
                    Object redisPassword = invokeNoArg(standalone, "getPassword");
                    assertThat(invokeNoArg(redisPassword, "isPresent")).isEqualTo(false);
                });
    }

    @Test
    void omitsPasswordAuthenticationWhenPasswordIsBlank() {
        Class<?> configClass = requireClass(REDIS_CONFIG_CLASS_NAME, "RedisConfiguration is not implemented yet.");
        Class<?> factoryClass = requireClass(LETTUCE_FACTORY_CLASS_NAME, "Spring Data Redis dependency is not added yet.");

        contextRunner(configClass)
                .withPropertyValues(
                        "tomato.redis.host=127.0.0.1",
                        "tomato.redis.port=6379",
                        "tomato.redis.database=0",
                        "tomato.redis.timeout-seconds=5",
                        "tomato.redis.password=   ")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    Object factory = context.getBean(factoryClass);
                    Object standalone = invokeNoArg(factory, "getStandaloneConfiguration");
                    Object redisPassword = invokeNoArg(standalone, "getPassword");
                    assertThat(invokeNoArg(redisPassword, "isPresent")).isEqualTo(false);
                });
    }

    @Test
    void failsStartupWithoutConnectionFactoryWhenHostIsBlank() {
        Class<?> configClass = requireClass(REDIS_CONFIG_CLASS_NAME, "RedisConfiguration is not implemented yet.");

        contextRunner(configClass)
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
        Class<?> configClass = requireClass(REDIS_CONFIG_CLASS_NAME, "RedisConfiguration is not implemented yet.");

        contextRunner(configClass)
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
        Class<?> configClass = requireClass(REDIS_CONFIG_CLASS_NAME, "RedisConfiguration is not implemented yet.");

        contextRunner(configClass)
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

    private ApplicationContextRunner contextRunner(Class<?> redisConfigClass) {
        return new ApplicationContextRunner()
                .withUserConfiguration(BaseTestConfig.class, redisConfigClass);
    }

    private Class<?> requireClass(String className, String message) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException exception) {
            throw new AssertionError(message, exception);
        }
    }

    private Object invokeNoArg(Object target, String methodName) {
        try {
            return target.getClass().getMethod(methodName).invoke(target);
        } catch (Exception exception) {
            throw new AssertionError("Failed invoking " + methodName + " on " + target.getClass().getName(), exception);
        }
    }

    @Configuration
    @EnableConfigurationProperties(RedisProperties.class)
    static class BaseTestConfig {
    }
}
