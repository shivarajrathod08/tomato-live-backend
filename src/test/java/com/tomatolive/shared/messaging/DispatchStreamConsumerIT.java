package com.tomatolive.shared.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomatolive.shared.config.RedisConfiguration;
import com.tomatolive.shared.config.RedisConnectivityIT;
import com.tomatolive.shared.config.RedisProperties;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.StreamRecords;

@Tag("redis")
@EnabledIfEnvironmentVariable(named = "TEST_REDIS_HOST", matches = ".+")
class DispatchStreamConsumerIT {

    private static final String HANDLER_CLASS = "com.tomatolive.shared.messaging.StreamEventHandler";
    private static final String CONSUMER_CLASS = "com.tomatolive.shared.messaging.DispatchStreamConsumer";

    @Test
    void ensuresGroupIdempotentlyReadsNewMessageHandlesAndAcknowledges() {
        withRedisContext((factory, client, consumer, handlerClass) -> {
            String streamKey = "tomato:dispatch:events:c30:" + UUID.randomUUID();
            String groupName = "c30-group-" + UUID.randomUUID();
            try {
                StreamEventMessage message = sampleMessage("ORDER_PAYMENT_SUCCEEDED");
                String publishedId = client.publish(streamKey, message);

                List<StreamEventRecord> handled = new ArrayList<>();
                Object handler = newHandler(handlerClass, handled::add);

                Object first = consumeBatch(
                        consumer, handlerClass, streamKey, groupName, "consumer-a", 10,
                        Duration.ZERO, Duration.ofMinutes(5), handler);
                Object second = consumeBatch(
                        consumer, handlerClass, streamKey, groupName, "consumer-a", 10,
                        Duration.ZERO, Duration.ofMinutes(5), handler);

                assertThat(invokeMethod(first, "acknowledgedCount")).isEqualTo(1);
                assertThat(invokeMethod(first, "failedCount")).isEqualTo(0);
                assertThat(invokeMethod(first, "malformedCount")).isEqualTo(0);
                assertThat(invokeMethod(second, "acknowledgedCount")).isEqualTo(0);
                assertThat(handled).hasSize(1);
                assertThat(handled.get(0).recordId()).isEqualTo(publishedId);
                assertThat(handled.get(0).message()).isEqualTo(message);
                assertThat(pendingCount(factory, streamKey, groupName)).isZero();
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void recoversIdlePendingMessageFromAnotherConsumerWithoutReclaimingFreshPending() {
        withRedisContext((factory, client, consumer, handlerClass) -> {
            String streamKey = "tomato:dispatch:events:c30:" + UUID.randomUUID();
            String groupName = "c30-group-" + UUID.randomUUID();
            try {
                client.ensureConsumerGroup(streamKey, groupName);
                StreamEventMessage message = sampleMessage("ORDER_READY_FOR_DISPATCH");
                String publishedId = client.publish(streamKey, message);

                List<StreamEventRecord> consumerARead = client.readGroup(
                        streamKey, groupName, "consumer-a", 1, Duration.ZERO);
                assertThat(consumerARead).hasSize(1);
                assertThat(pendingCount(factory, streamKey, groupName)).isEqualTo(1L);

                List<StreamEventRecord> handled = new ArrayList<>();
                Object handler = newHandler(handlerClass, handled::add);

                Object premature = consumeBatch(
                        consumer, handlerClass, streamKey, groupName, "consumer-b", 10,
                        Duration.ZERO, Duration.ofMinutes(5), handler);
                assertThat(invokeMethod(premature, "acknowledgedCount")).isEqualTo(0);
                assertThat(handled).isEmpty();
                assertThat(pendingCount(factory, streamKey, groupName)).isEqualTo(1L);

                Object recovered = consumeBatch(
                        consumer, handlerClass, streamKey, groupName, "consumer-b", 10,
                        Duration.ZERO, Duration.ZERO, handler);
                assertThat(invokeMethod(recovered, "acknowledgedCount")).isEqualTo(1);
                assertThat(handled).hasSize(1);
                assertThat(handled.get(0).recordId()).isEqualTo(publishedId);
                assertThat(handled.get(0).message().eventId()).isEqualTo(message.eventId());
                assertThat(pendingCount(factory, streamKey, groupName)).isZero();
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void leavesFailedMessagePendingAndProcessesIndependentValidMessage() {
        withRedisContext((factory, client, consumer, handlerClass) -> {
            String streamKey = "tomato:dispatch:events:c30:" + UUID.randomUUID();
            String groupName = "c30-group-" + UUID.randomUUID();
            try {
                client.ensureConsumerGroup(streamKey, groupName);
                String failingId = client.publish(streamKey, sampleMessage("ORDER_READY_FOR_DISPATCH"));
                String validId = client.publish(streamKey, sampleMessage("ORDER_PAYMENT_SUCCEEDED"));

                List<String> handled = new ArrayList<>();
                Object handler = newHandler(handlerClass, record -> {
                    if (record.recordId().equals(failingId)) {
                        throw new IllegalStateException("downstream failure");
                    }
                    handled.add(record.recordId());
                });

                Object result = consumeBatch(
                        consumer, handlerClass, streamKey, groupName, "consumer-a", 10,
                        Duration.ZERO, Duration.ofMinutes(5), handler);

                assertThat(invokeMethod(result, "acknowledgedCount")).isEqualTo(1);
                assertThat(invokeMethod(result, "failedCount")).isEqualTo(1);
                assertThat(invokeMethod(result, "malformedCount")).isEqualTo(0);
                assertThat(handled).containsExactly(validId);
                assertThat(pendingCount(factory, streamKey, groupName)).isEqualTo(1L);
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void leavesMalformedStreamEntryPendingWithoutSilentAcknowledgementAndHandlesValidEntry() {
        withRedisContext((factory, client, consumer, handlerClass) -> {
            String streamKey = "tomato:dispatch:events:c30:" + UUID.randomUUID();
            String groupName = "c30-group-" + UUID.randomUUID();
            try {
                client.ensureConsumerGroup(streamKey, groupName);
                appendMalformedEntry(factory, streamKey);
                String validId = client.publish(streamKey, sampleMessage("ORDER_READY_FOR_DISPATCH"));

                List<String> handled = new ArrayList<>();
                Object handler = newHandler(handlerClass, record -> handled.add(record.recordId()));

                Object result = consumeBatch(
                        consumer, handlerClass, streamKey, groupName, "consumer-a", 2,
                        Duration.ZERO, Duration.ofMinutes(5), handler);

                assertThat(invokeMethod(result, "acknowledgedCount")).isEqualTo(1);
                assertThat(invokeMethod(result, "failedCount")).isEqualTo(0);
                assertThat(invokeMethod(result, "malformedCount")).isEqualTo(1);
                assertThat(handled).containsExactly(validId);
                assertThat(pendingCount(factory, streamKey, groupName)).isEqualTo(1L);
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void respectsBoundedBatchSizeAcrossMultipleMessages() {
        withRedisContext((factory, client, consumer, handlerClass) -> {
            String streamKey = "tomato:dispatch:events:c30:" + UUID.randomUUID();
            String groupName = "c30-group-" + UUID.randomUUID();
            try {
                client.ensureConsumerGroup(streamKey, groupName);
                client.publish(streamKey, sampleMessage("ORDER_PAYMENT_SUCCEEDED"));
                client.publish(streamKey, sampleMessage("ORDER_PAYMENT_SUCCEEDED"));
                client.publish(streamKey, sampleMessage("ORDER_PAYMENT_SUCCEEDED"));

                List<String> handled = new ArrayList<>();
                Object handler = newHandler(handlerClass, record -> handled.add(record.recordId()));

                Object first = consumeBatch(
                        consumer, handlerClass, streamKey, groupName, "consumer-a", 2,
                        Duration.ZERO, Duration.ofMinutes(5), handler);
                Object second = consumeBatch(
                        consumer, handlerClass, streamKey, groupName, "consumer-a", 2,
                        Duration.ZERO, Duration.ofMinutes(5), handler);

                assertThat(invokeMethod(first, "acknowledgedCount")).isEqualTo(2);
                assertThat(invokeMethod(second, "acknowledgedCount")).isEqualTo(1);
                assertThat(handled).hasSize(3);
                assertThat(pendingCount(factory, streamKey, groupName)).isZero();
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    private StreamEventMessage sampleMessage(String eventType) {
        return new StreamEventMessage(
                UUID.randomUUID(),
                "ORDER",
                UUID.randomUUID(),
                eventType,
                "{\"ok\":true}",
                Instant.parse("2026-12-24T13:00:00Z"));
    }

    private void appendMalformedEntry(RedisConnectionFactory factory, String streamKey) {
        try (RedisConnection connection = factory.getConnection()) {
            connection.streamCommands().xAdd(StreamRecords.rawBytes(Map.of(
                    "aggregate_type".getBytes(StandardCharsets.UTF_8),
                    "ORDER".getBytes(StandardCharsets.UTF_8)))
                    .withStreamKey(streamKey.getBytes(StandardCharsets.UTF_8)));
        }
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

    private void withRedisContext(ConsumerTestAction action) {
        String host = RedisConnectivityIT.validateTestRedisHost(requireEnv("TEST_REDIS_HOST"));
        String port = requireEnv("TEST_REDIS_PORT");
        String database = optionalEnv("TEST_REDIS_DATABASE", "0");
        String timeoutSeconds = optionalEnv("TEST_REDIS_TIMEOUT_SECONDS", "5");
        String password = System.getenv("TEST_REDIS_PASSWORD");

        Class<?> handlerClass = requireClass(HANDLER_CLASS);
        Class<?> consumerClass = requireClass(CONSUMER_CLASS);

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(TestConfig.class, RedisConfiguration.class, RedisStreamClient.class)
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
            RedisStreamClient client = context.getBean(RedisStreamClient.class);
            Object consumer = newConsumer(consumerClass, client);
            action.execute(factory, client, consumer, handlerClass);
        });
    }

    private Object consumeBatch(
            Object consumer,
            Class<?> handlerClass,
            String streamKey,
            String groupName,
            String consumerName,
            int batchSize,
            Duration blockTimeout,
            Duration minIdleTime,
            Object handler) {
        return invokeMethod(
                consumer,
                "consumeBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class, Duration.class, handlerClass},
                streamKey, groupName, consumerName, batchSize, blockTimeout, minIdleTime, handler);
    }

    private Class<?> requireClass(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException exception) {
            throw new AssertionError(className + " is not implemented yet.", exception);
        }
    }

    private Object newConsumer(Class<?> consumerClass, RedisStreamClient client) {
        try {
            Constructor<?> constructor = consumerClass.getConstructor(RedisStreamClient.class);
            return constructor.newInstance(client);
        } catch (Exception exception) {
            throw new AssertionError("Failed creating DispatchStreamConsumer.", exception);
        }
    }

    private Object newHandler(Class<?> handlerClass, java.util.function.Consumer<StreamEventRecord> delegate) {
        return Proxy.newProxyInstance(
                handlerClass.getClassLoader(),
                new Class<?>[]{handlerClass},
                (proxy, method, args) -> {
                    if (method.getName().equals("handle")) {
                        delegate.accept((StreamEventRecord) args[0]);
                        return null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private Object invokeMethod(Object target, String name) {
        return invokeMethod(target, name, new Class<?>[0]);
    }

    private Object invokeMethod(Object target, String name, Class<?>[] parameterTypes, Object... args) {
        try {
            Method method = target.getClass().getMethod(name, parameterTypes);
            return method.invoke(target, args);
        } catch (InvocationTargetException exception) {
            throw new AssertionError("Invocation of " + name + " failed.", exception.getCause());
        } catch (Exception exception) {
            throw new AssertionError("Failed invoking " + name + " on " + target.getClass().getName(), exception);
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
    interface ConsumerTestAction {
        void execute(
                RedisConnectionFactory factory,
                RedisStreamClient client,
                Object consumer,
                Class<?> handlerClass);
    }

    @Configuration
    @EnableConfigurationProperties(RedisProperties.class)
    static class TestConfig {
    }
}
