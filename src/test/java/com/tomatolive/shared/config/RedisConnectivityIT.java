package com.tomatolive.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

@Tag("redis")
@EnabledIfEnvironmentVariable(named = "TEST_REDIS_HOST", matches = ".+")
public class RedisConnectivityIT {

    private static final String REDIS_CONFIG_CLASS_NAME =
            "com.tomatolive.shared.config.RedisConfiguration";
    private static final String CONNECTION_FACTORY_CLASS_NAME =
            "org.springframework.data.redis.connection.RedisConnectionFactory";
    private static final Set<String> ALLOWED_LOOPBACK_HOSTS = Set.of("127.0.0.1", "localhost", "::1");

    @Test
    void connectsToDisposableLoopbackRedisAndRespondsToPing() {
        String host = validateTestRedisHost(requireEnv("TEST_REDIS_HOST"));
        String port = requireEnv("TEST_REDIS_PORT");
        String database = optionalEnv("TEST_REDIS_DATABASE", "0");
        String timeoutSeconds = optionalEnv("TEST_REDIS_TIMEOUT_SECONDS", "5");
        String password = System.getenv("TEST_REDIS_PASSWORD");

        Class<?> configClass = requireClass(REDIS_CONFIG_CLASS_NAME, "RedisConfiguration is not implemented yet.");
        Class<?> factoryClass = requireClass(CONNECTION_FACTORY_CLASS_NAME, "Spring Data Redis dependency is not added yet.");

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(TestConfig.class, configClass)
                .withPropertyValues(
                        "tomato.redis.host=" + host,
                        "tomato.redis.port=" + port,
                        "tomato.redis.database=" + database,
                        "tomato.redis.timeout-seconds=" + timeoutSeconds);
        if (password != null && !password.isBlank()) {
            runner = runner.withPropertyValues("tomato.redis.password=" + password);
        }

        runner.run(context -> {
            assertThat(context).hasNotFailed();
            Object factory = context.getBean(factoryClass);
            try (AutoCloseable connection = (AutoCloseable) factory.getClass().getMethod("getConnection").invoke(factory)) {
                Object pong = connection.getClass().getMethod("ping").invoke(connection);
                assertThat(pong).isEqualTo("PONG");
            } catch (Exception exception) {
                throw new AssertionError("Redis PING failed.", exception);
            }
        });
    }

    public static String validateTestRedisHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) {
            throw new IllegalArgumentException(
                    "TEST_REDIS_HOST must specify a loopback host: 127.0.0.1, localhost, or ::1.");
        }
        String normalized = rawHost.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        if (!ALLOWED_LOOPBACK_HOSTS.contains(normalized)) {
            throw new IllegalArgumentException(
                    "TEST_REDIS_HOST is not allowed; only loopback hosts (127.0.0.1, localhost, ::1) are permitted.");
        }
        return normalized;
    }

    private Class<?> requireClass(String className, String message) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException exception) {
            throw new AssertionError(message, exception);
        }
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return value;
    }

    private static String optionalEnv(String name, String defaultValue) {
        String value = System.getenv(name);
        return (value == null || value.isBlank()) ? defaultValue : value;
    }

    @Configuration
    @EnableConfigurationProperties(RedisProperties.class)
    static class TestConfig {
    }
}
