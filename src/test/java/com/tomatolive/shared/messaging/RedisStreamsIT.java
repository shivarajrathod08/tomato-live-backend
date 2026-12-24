package com.tomatolive.shared.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomatolive.shared.config.RedisConfiguration;
import com.tomatolive.shared.config.RedisConnectivityIT;
import com.tomatolive.shared.config.RedisProperties;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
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

    @Test
    void publishesEventCreatesGroupIdempotentlyWithoutDeletingDataReadsAndAcknowledges() {
        withRedisContext((factory, client) -> {
            String streamKey = "tomato:dispatch:events:it:" + UUID.randomUUID();
            String groupName = "it-group-" + UUID.randomUUID();
            try {
                StreamEventMessage message = new StreamEventMessage(
                        UUID.randomUUID(),
                        "ORDER",
                        UUID.randomUUID(),
                        "ORDER_PAYMENT_SUCCEEDED",
                        "{\"paymentId\":\"" + UUID.randomUUID() + "\"}",
                        Instant.parse("2026-12-24T10:15:30Z"));

                String publishedId = client.publish(streamKey, message);
                assertThat(publishedId).isNotBlank();

                client.ensureConsumerGroup(streamKey, groupName);
                client.ensureConsumerGroup(streamKey, groupName);

                List<StreamEventRecord> records = client.readGroup(
                        streamKey, groupName, "consumer-1", 10, Duration.ZERO);

                assertThat(records).hasSize(1);
                StreamEventRecord record = records.get(0);
                assertThat(record.recordId()).isEqualTo(publishedId);
                assertThat(record.streamKey()).isEqualTo(streamKey);
                assertThat(record.message()).isEqualTo(message);

                assertThat(client.readGroup(streamKey, groupName, "consumer-1", 10, Duration.ZERO)).isEmpty();
                assertThat(client.readGroup(streamKey, groupName, "consumer-1", 10, Duration.ofMillis(50))).isEmpty();
                assertThat(client.acknowledge(streamKey, groupName, publishedId)).isTrue();
                assertThat(client.acknowledge(streamKey, groupName, publishedId)).isFalse();
                assertThat(pendingCount(factory, streamKey, groupName)).isZero();
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void leavesMessagePendingWhenHandlerFailsAndAcknowledgesAfterSuccessfulProcessing() {
        withRedisContext((factory, client) -> {
            String streamKey = "tomato:dispatch:events:it:" + UUID.randomUUID();
            String groupName = "it-group-" + UUID.randomUUID();
            try {
                client.ensureConsumerGroup(streamKey, groupName);

                StreamEventMessage failedMessage = new StreamEventMessage(
                        UUID.randomUUID(),
                        "ORDER",
                        UUID.randomUUID(),
                        "ORDER_READY_FOR_DISPATCH",
                        "{\"attempt\":1}",
                        Instant.parse("2026-12-24T10:20:00Z"));
                String failedId = client.publish(streamKey, failedMessage);

                assertThatThrownBy(() -> client.processNextBatch(
                        streamKey,
                        groupName,
                        "consumer-1",
                        10,
                        Duration.ZERO,
                        record -> {
                            throw new IllegalStateException("downstream failure");
                        }))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("downstream failure");

                assertThat(pendingCount(factory, streamKey, groupName)).isEqualTo(1L);
                assertThat(client.acknowledge(streamKey, groupName, failedId)).isTrue();
                assertThat(pendingCount(factory, streamKey, groupName)).isZero();

                StreamEventMessage successMessage = new StreamEventMessage(
                        UUID.randomUUID(),
                        "ORDER",
                        UUID.randomUUID(),
                        "ORDER_READY_FOR_DISPATCH",
                        "{\"attempt\":2}",
                        Instant.parse("2026-12-24T10:21:00Z"));
                client.publish(streamKey, successMessage);

                AtomicReference<StreamEventRecord> handled = new AtomicReference<>();
                int count = client.processNextBatch(
                        streamKey, groupName, "consumer-1", 10, Duration.ZERO, handled::set);

                assertThat(count).isEqualTo(1);
                assertThat(handled.get()).isNotNull();
                assertThat(handled.get().message()).isEqualTo(successMessage);
                assertThat(pendingCount(factory, streamKey, groupName)).isZero();
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void failsSafelyWhenReadingFromMissingStreamOrGroup() {
        withRedisContext((factory, client) -> {
            String missingStream = "tomato:dispatch:events:missing:" + UUID.randomUUID();
            String missingGroup = "missing-group-" + UUID.randomUUID();

            assertThatThrownBy(() -> client.readGroup(
                    missingStream, missingGroup, "consumer-1", 10, Duration.ZERO))
                    .isInstanceOf(RedisStreamException.class)
                    .hasMessageContaining(missingStream);
        });
    }

    private void withRedisContext(StreamTestAction action) {
        String host = RedisConnectivityIT.validateTestRedisHost(requireEnv("TEST_REDIS_HOST"));
        String port = requireEnv("TEST_REDIS_PORT");
        String database = optionalEnv("TEST_REDIS_DATABASE", "0");
        String timeoutSeconds = optionalEnv("TEST_REDIS_TIMEOUT_SECONDS", "5");
        String password = System.getenv("TEST_REDIS_PASSWORD");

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
            action.execute(
                    context.getBean(RedisConnectionFactory.class),
                    context.getBean(RedisStreamClient.class));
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
        void execute(RedisConnectionFactory factory, RedisStreamClient client);
    }

    @Configuration
    @EnableConfigurationProperties(RedisProperties.class)
    static class TestConfig {
    }
}
