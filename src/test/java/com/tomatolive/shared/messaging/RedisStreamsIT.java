package com.tomatolive.shared.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomatolive.shared.config.RedisConfiguration;
import com.tomatolive.shared.config.RedisConnectivityIT;
import com.tomatolive.shared.config.RedisProperties;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;

@Tag("redis")
@EnabledIfEnvironmentVariable(named = "TEST_REDIS_HOST", matches = ".+")
class RedisStreamsIT {

    private static final String MESSAGE_CLASS = "com.tomatolive.shared.messaging.StreamEventMessage";
    private static final String EXCEPTION_CLASS = "com.tomatolive.shared.messaging.RedisStreamException";
    private static final String CLIENT_CLASS = "com.tomatolive.shared.messaging.RedisStreamClient";

    @Test
    void publishesEventCreatesGroupIdempotentlyWithoutDeletingDataReadsAndAcknowledges() {
        withRedisContext((factory, client, messageClass) -> {
            String streamKey = "tomato:dispatch:events:it:" + UUID.randomUUID();
            String groupName = "it-group-" + UUID.randomUUID();
            try {
                UUID eventId = UUID.randomUUID();
                UUID aggregateId = UUID.randomUUID();
                Instant createdAt = Instant.parse("2026-12-24T10:15:30Z");
                String payload = "{\"paymentId\":\"" + UUID.randomUUID() + "\"}";
                Object message = newMessage(
                        messageClass, eventId, "ORDER", aggregateId, "ORDER_PAYMENT_SUCCEEDED", payload, createdAt);

                String publishedId = (String) invokeMethod(
                        client, "publish", new Class<?>[]{String.class, messageClass}, streamKey, message);
                assertThat(publishedId).isNotBlank();

                invokeMethod(client, "ensureConsumerGroup", new Class<?>[]{String.class, String.class}, streamKey, groupName);
                invokeMethod(client, "ensureConsumerGroup", new Class<?>[]{String.class, String.class}, streamKey, groupName);

                List<?> records = (List<?>) invokeMethod(
                        client,
                        "readGroup",
                        new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class},
                        streamKey, groupName, "consumer-1", 10, Duration.ZERO);

                assertThat(records).hasSize(1);
                Object record = records.get(0);
                assertThat(invokeMethod(record, "recordId")).isEqualTo(publishedId);
                assertThat(invokeMethod(record, "streamKey")).isEqualTo(streamKey);
                assertThat(invokeMethod(record, "message")).isEqualTo(message);

                List<?> empty = (List<?>) invokeMethod(
                        client,
                        "readGroup",
                        new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class},
                        streamKey, groupName, "consumer-1", 10, Duration.ZERO);
                assertThat(empty).isEmpty();

                Boolean firstAck = (Boolean) invokeMethod(
                        client, "acknowledge", new Class<?>[]{String.class, String.class, String.class},
                        streamKey, groupName, publishedId);
                assertThat(firstAck).isTrue();

                Boolean secondAck = (Boolean) invokeMethod(
                        client, "acknowledge", new Class<?>[]{String.class, String.class, String.class},
                        streamKey, groupName, publishedId);
                assertThat(secondAck).isFalse();

                assertThat(pendingCount(factory, streamKey, groupName)).isZero();
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void leavesMessagePendingWhenHandlerFailsAndAcknowledgesAfterSuccessfulProcessing() {
        withRedisContext((factory, client, messageClass) -> {
            String streamKey = "tomato:dispatch:events:it:" + UUID.randomUUID();
            String groupName = "it-group-" + UUID.randomUUID();
            try {
                invokeMethod(client, "ensureConsumerGroup", new Class<?>[]{String.class, String.class}, streamKey, groupName);

                Object failedMessage = newMessage(
                        messageClass,
                        UUID.randomUUID(),
                        "ORDER",
                        UUID.randomUUID(),
                        "ORDER_READY_FOR_DISPATCH",
                        "{\"attempt\":1}",
                        Instant.parse("2026-12-24T10:20:00Z"));
                String failedId = (String) invokeMethod(
                        client, "publish", new Class<?>[]{String.class, messageClass}, streamKey, failedMessage);

                Consumer<Object> failingHandler = record -> {
                    throw new IllegalStateException("downstream failure");
                };

                assertThatThrownBy(() -> invokeMethodUnwrapped(
                        client,
                        "processNextBatch",
                        new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class, Consumer.class},
                        streamKey, groupName, "consumer-1", 10, Duration.ZERO, failingHandler))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("downstream failure");

                assertThat(pendingCount(factory, streamKey, groupName)).isEqualTo(1L);

                Boolean manualAck = (Boolean) invokeMethod(
                        client, "acknowledge", new Class<?>[]{String.class, String.class, String.class},
                        streamKey, groupName, failedId);
                assertThat(manualAck).isTrue();
                assertThat(pendingCount(factory, streamKey, groupName)).isZero();

                Object successMessage = newMessage(
                        messageClass,
                        UUID.randomUUID(),
                        "ORDER",
                        UUID.randomUUID(),
                        "ORDER_READY_FOR_DISPATCH",
                        "{\"attempt\":2}",
                        Instant.parse("2026-12-24T10:21:00Z"));
                invokeMethod(client, "publish", new Class<?>[]{String.class, messageClass}, streamKey, successMessage);

                AtomicReference<Object> handled = new AtomicReference<>();
                Consumer<Object> succeedingHandler = handled::set;
                Integer count = (Integer) invokeMethod(
                        client,
                        "processNextBatch",
                        new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class, Consumer.class},
                        streamKey, groupName, "consumer-1", 10, Duration.ZERO, succeedingHandler);

                assertThat(count).isEqualTo(1);
                assertThat(handled.get()).isNotNull();
                assertThat(invokeMethod(handled.get(), "message")).isEqualTo(successMessage);
                assertThat(pendingCount(factory, streamKey, groupName)).isZero();
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void failsSafelyWhenReadingFromMissingStreamOrGroup() {
        withRedisContext((factory, client, messageClass) -> {
            Class<?> exceptionClass = requireClass(EXCEPTION_CLASS);
            String missingStream = "tomato:dispatch:events:missing:" + UUID.randomUUID();
            String missingGroup = "missing-group-" + UUID.randomUUID();

            assertThatThrownBy(() -> invokeMethodUnwrapped(
                    client,
                    "readGroup",
                    new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class},
                    missingStream, missingGroup, "consumer-1", 10, Duration.ZERO))
                    .isInstanceOf(exceptionClass)
                    .hasMessageContaining(missingStream);
        });
    }

    private void withRedisContext(StreamTestAction action) {
        String host = RedisConnectivityIT.validateTestRedisHost(requireEnv("TEST_REDIS_HOST"));
        String port = requireEnv("TEST_REDIS_PORT");
        String database = optionalEnv("TEST_REDIS_DATABASE", "0");
        String timeoutSeconds = optionalEnv("TEST_REDIS_TIMEOUT_SECONDS", "5");
        String password = System.getenv("TEST_REDIS_PASSWORD");

        Class<?> clientClass = requireClass(CLIENT_CLASS);
        Class<?> messageClass = requireClass(MESSAGE_CLASS);

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(TestConfig.class, RedisConfiguration.class)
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
            RedisConnectionFactory factory = context.getBean(RedisConnectionFactory.class);
            Object client = newClient(clientClass, factory);
            action.execute(factory, client, messageClass);
        });
    }

    private long pendingCount(RedisConnectionFactory factory, String streamKey, String groupName) {
        try (RedisConnection connection = factory.getConnection()) {
            PendingMessagesSummary summary = connection.streamCommands()
                    .xPending(streamKey.getBytes(StandardCharsets.UTF_8), groupName);
            return summary == null ? 0L : summary.getTotalPendingMessages();
        }
    }

    private void deleteStream(RedisConnectionFactory factory, String streamKey) {
        try (RedisConnection connection = factory.getConnection()) {
            connection.keyCommands().del(streamKey.getBytes(StandardCharsets.UTF_8));
        }
    }

    private Class<?> requireClass(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException exception) {
            throw new AssertionError(className + " is not implemented yet.", exception);
        }
    }

    private Object newClient(Class<?> clientClass, RedisConnectionFactory connectionFactory) {
        try {
            Constructor<?> constructor = clientClass.getConstructor(RedisConnectionFactory.class);
            return constructor.newInstance(connectionFactory);
        } catch (Exception exception) {
            throw new AssertionError("Failed creating RedisStreamClient.", exception);
        }
    }

    private Object newMessage(
            Class<?> messageClass,
            UUID eventId,
            String aggregateType,
            UUID aggregateId,
            String eventType,
            String payloadJson,
            Instant createdAt) {
        try {
            Constructor<?> constructor = messageClass.getConstructor(
                    UUID.class, String.class, UUID.class, String.class, String.class, Instant.class);
            return constructor.newInstance(eventId, aggregateType, aggregateId, eventType, payloadJson, createdAt);
        } catch (Exception exception) {
            throw new AssertionError("Failed creating StreamEventMessage.", exception);
        }
    }

    private Object invokeMethod(Object target, String name) {
        return invokeMethod(target, name, new Class<?>[0]);
    }

    private Object invokeMethod(Object target, String name, Class<?>[] parameterTypes, Object... args) {
        try {
            return invokeMethodUnwrapped(target, name, parameterTypes, args);
        } catch (Throwable throwable) {
            throw new AssertionError("Failed invoking " + name + " on " + target.getClass().getName(), throwable);
        }
    }

    private Object invokeMethodUnwrapped(Object target, String name, Class<?>[] parameterTypes, Object... args)
            throws Throwable {
        Method method = target.getClass().getMethod(name, parameterTypes);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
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

    @FunctionalInterface
    interface StreamTestAction {
        void execute(RedisConnectionFactory factory, Object client, Class<?> messageClass);
    }

    @Configuration
    @EnableConfigurationProperties(RedisProperties.class)
    static class TestConfig {
    }
}
