package com.tomatolive.shared.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomatolive.shared.config.RedisConnectivityIT;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import com.tomatolive.shared.persistence.OutboxEventRepository;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@Tag("postgres")
@Tag("redis")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+")
@EnabledIfEnvironmentVariable(named = "TEST_REDIS_HOST", matches = ".+")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "tomato.security.jwt-secret=test-only-jwt-secret-value-at-least-32-bytes",
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-for-outbox-publisher",
                "tomato.payment.webhook-tolerance-seconds=300",
                "spring.flyway.enabled=true"
        })
class OutboxDispatchPublisherIT {

    private static final String PUBLISHER_CLASS = "com.tomatolive.shared.messaging.OutboxDispatchPublisher";
    private static final Duration LEASE_DURATION = Duration.ofMinutes(2);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(30);

    @DynamicPropertySource
    static void configureInfrastructure(DynamicPropertyRegistry registry) {
        String dbUrl = IdentitySchemaPostgresIT.validateTestDbUrl(requireEnv("TEST_DB_URL"));
        String dbUsername = requireEnv("TEST_DB_USERNAME");
        String dbPassword = requireEnv("TEST_DB_PASSWORD");
        String redisHost = RedisConnectivityIT.validateTestRedisHost(requireEnv("TEST_REDIS_HOST"));
        String redisPort = requireEnv("TEST_REDIS_PORT");
        String redisDatabase = optionalEnv("TEST_REDIS_DATABASE", "0");
        String redisTimeout = optionalEnv("TEST_REDIS_TIMEOUT_SECONDS", "5");
        String redisPassword = System.getenv("TEST_REDIS_PASSWORD");

        registry.add("tomato.database.url", () -> dbUrl);
        registry.add("tomato.database.username", () -> dbUsername);
        registry.add("tomato.database.password", () -> dbPassword);
        registry.add("tomato.redis.host", () -> redisHost);
        registry.add("tomato.redis.port", () -> redisPort);
        registry.add("tomato.redis.database", () -> redisDatabase);
        registry.add("tomato.redis.timeout-seconds", () -> redisTimeout);
        if (redisPassword != null && !redisPassword.isBlank()) {
            registry.add("tomato.redis.password", () -> redisPassword);
        }
    }

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private RedisConnectionFactory redisConnectionFactory;

    @Autowired
    private RedisStreamClient redisStreamClient;

    @BeforeEach
    @AfterEach
    void cleanup() {
        jdbcTemplate.execute("DELETE FROM outbox_events");
        try (RedisConnection connection = redisConnectionFactory.getConnection()) {
            connection.keyCommands().del(RedisStreamConstants.DISPATCH_STREAM_KEY.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void claimsPublishesAndMarksOutboxEventPublishedWithStreamRecordId() {
        Object publisher = requirePublisherBean();
        UUID eventId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-12-24T12:00:00Z");
        String payload = "{\"orderId\":\"" + orderId + "\",\"paymentId\":\"" + UUID.randomUUID() + "\"}";
        outboxEventRepository.insertIfAbsent(
                eventId,
                "ORDER",
                orderId,
                "ORDER_PAYMENT_SUCCEEDED",
                payload,
                OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC));

        Object publishedCount = invokeMethod(
                publisher,
                "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "it-publisher-1", 10, LEASE_DURATION, RETRY_DELAY);
        assertThat(publishedCount).isEqualTo(1);

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, attempts, locked_at, locked_by, lock_token, last_error, published_at, stream_record_id "
                        + "FROM outbox_events WHERE id = ?",
                eventId);
        assertThat(row.get("status")).isEqualTo("PUBLISHED");
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat(row.get("locked_at")).isNull();
        assertThat(row.get("locked_by")).isNull();
        assertThat(row.get("lock_token")).isNull();
        assertThat(row.get("last_error")).isNull();
        assertThat(row.get("published_at")).isNotNull();
        String streamRecordId = (String) row.get("stream_record_id");
        assertThat(streamRecordId).isNotBlank();

        String groupName = "it-verify-" + UUID.randomUUID();
        redisStreamClient.ensureConsumerGroup(RedisStreamConstants.DISPATCH_STREAM_KEY, groupName);
        List<StreamEventRecord> records = redisStreamClient.readGroup(
                RedisStreamConstants.DISPATCH_STREAM_KEY, groupName, "consumer-1", 10, Duration.ZERO);
        assertThat(records).hasSize(1);
        assertThat(records.get(0).recordId()).isEqualTo(streamRecordId);
        assertThat(records.get(0).message().eventId()).isEqualTo(eventId);
        assertThat(records.get(0).message().aggregateId()).isEqualTo(orderId);
        assertThat(records.get(0).message().eventType()).isEqualTo("ORDER_PAYMENT_SUCCEEDED");

        Object secondRunCount = invokeMethod(
                publisher,
                "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "it-publisher-1", 10, LEASE_DURATION, RETRY_DELAY);
        assertThat(secondRunCount).isEqualTo(0);
    }

    @Test
    void concurrentPublishersDoNotClaimSamePendingEvent() throws Exception {
        requirePublisherBean();
        UUID eventId = UUID.randomUUID();
        Instant now = Instant.now();
        outboxEventRepository.insertIfAbsent(
                eventId,
                "ORDER",
                UUID.randomUUID(),
                "ORDER_READY_FOR_DISPATCH",
                "{\"ready\":true}",
                OffsetDateTime.ofInstant(now.minusSeconds(10), ZoneOffset.UTC));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<List<?>> first = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return (List<?>) invokeMethod(
                        outboxEventRepository,
                        "claimPendingBatch",
                        new Class<?>[]{String.class, int.class, Instant.class, Duration.class},
                        "worker-a", 10, now, LEASE_DURATION);
            });
            Future<List<?>> second = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return (List<?>) invokeMethod(
                        outboxEventRepository,
                        "claimPendingBatch",
                        new Class<?>[]{String.class, int.class, Instant.class, Duration.class},
                        "worker-b", 10, now, LEASE_DURATION);
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int totalClaimed = first.get(30, TimeUnit.SECONDS).size() + second.get(30, TimeUnit.SECONDS).size();
            assertThat(totalClaimed).isEqualTo(1);
        }
    }

    @Test
    void preventsStaleLockTokenFromOverwritingReclaimedEventEvenForSameWorkerIdentity() {
        requirePublisherBean();
        UUID eventId = UUID.randomUUID();
        Instant now = Instant.now();
        outboxEventRepository.insertIfAbsent(
                eventId,
                "ORDER",
                UUID.randomUUID(),
                "ORDER_READY_FOR_DISPATCH",
                "{\"fenced\":true}",
                OffsetDateTime.ofInstant(now.minusSeconds(60), ZoneOffset.UTC));

        List<?> firstClaim = (List<?>) invokeMethod(
                outboxEventRepository,
                "claimPendingBatch",
                new Class<?>[]{String.class, int.class, Instant.class, Duration.class},
                "worker-same", 10, now, LEASE_DURATION);
        assertThat(firstClaim).hasSize(1);
        UUID tokenA = (UUID) invokeMethod(firstClaim.get(0), "lockToken");
        assertThat(tokenA).isNotNull();

        OffsetDateTime staleLockedAt = OffsetDateTime.ofInstant(now.minus(Duration.ofMinutes(10)), ZoneOffset.UTC);
        jdbcTemplate.update("UPDATE outbox_events SET locked_at = ? WHERE id = ?", staleLockedAt, eventId);

        List<?> reclaim = (List<?>) invokeMethod(
                outboxEventRepository,
                "claimPendingBatch",
                new Class<?>[]{String.class, int.class, Instant.class, Duration.class},
                "worker-same", 10, now, LEASE_DURATION);
        assertThat(reclaim).hasSize(1);
        UUID tokenB = (UUID) invokeMethod(reclaim.get(0), "lockToken");
        assertThat(tokenB).isNotNull().isNotEqualTo(tokenA);

        Boolean stalePublish = (Boolean) invokeMethod(
                outboxEventRepository,
                "markPublished",
                new Class<?>[]{UUID.class, UUID.class, String.class, Instant.class},
                eventId, tokenA, "1-0", now);
        Boolean staleRetry = (Boolean) invokeMethod(
                outboxEventRepository,
                "markRetryableFailure",
                new Class<?>[]{UUID.class, UUID.class, Instant.class, String.class},
                eventId, tokenA, now.plus(RETRY_DELAY), "stale error");

        assertThat(stalePublish).isFalse();
        assertThat(staleRetry).isFalse();

        Map<String, Object> midRow = jdbcTemplate.queryForMap(
                "SELECT status, attempts, lock_token, stream_record_id, last_error FROM outbox_events WHERE id = ?",
                eventId);
        assertThat(midRow.get("status")).isEqualTo("PROCESSING");
        assertThat(midRow.get("attempts")).isEqualTo(2);
        assertThat(midRow.get("lock_token")).isEqualTo(tokenB);
        assertThat(midRow.get("stream_record_id")).isNull();
        assertThat(midRow.get("last_error")).isNull();

        Boolean currentPublish = (Boolean) invokeMethod(
                outboxEventRepository,
                "markPublished",
                new Class<?>[]{UUID.class, UUID.class, String.class, Instant.class},
                eventId, tokenB, "2-0", now);
        assertThat(currentPublish).isTrue();

        Map<String, Object> finalRow = jdbcTemplate.queryForMap(
                "SELECT status, lock_token, locked_by, locked_at, stream_record_id FROM outbox_events WHERE id = ?",
                eventId);
        assertThat(finalRow.get("status")).isEqualTo("PUBLISHED");
        assertThat(finalRow.get("lock_token")).isNull();
        assertThat(finalRow.get("locked_by")).isNull();
        assertThat(finalRow.get("locked_at")).isNull();
        assertThat(finalRow.get("stream_record_id")).isEqualTo("2-0");
    }

    @Test
    void recoversStaleProcessingClaimAndRepublishesWithSameEventId() {
        Object publisher = requirePublisherBean();
        UUID eventId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID staleLockToken = UUID.randomUUID();
        OffsetDateTime staleLockedAt = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(10);
        jdbcTemplate.update(
                "INSERT INTO outbox_events "
                        + "(id, aggregate_type, aggregate_id, event_type, payload, status, attempts, "
                        + "next_attempt_at, locked_at, locked_by, lock_token, created_at) "
                        + "VALUES (?, 'ORDER', ?, 'ORDER_READY_FOR_DISPATCH', ?::jsonb, 'PROCESSING', 1, ?, ?, 'crashed-worker', ?, ?)",
                eventId, orderId, "{\"recovered\":true}", staleLockedAt, staleLockedAt, staleLockToken, staleLockedAt);

        Object count = invokeMethod(
                publisher,
                "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "recovery-worker", 10, LEASE_DURATION, RETRY_DELAY);
        assertThat(count).isEqualTo(1);

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, attempts, locked_by, lock_token, stream_record_id FROM outbox_events WHERE id = ?",
                eventId);
        assertThat(row.get("status")).isEqualTo("PUBLISHED");
        assertThat(row.get("attempts")).isEqualTo(2);
        assertThat(row.get("locked_by")).isNull();
        assertThat(row.get("lock_token")).isNull();
        assertThat((String) row.get("stream_record_id")).isNotBlank();

        String groupName = "it-recovery-" + UUID.randomUUID();
        redisStreamClient.ensureConsumerGroup(RedisStreamConstants.DISPATCH_STREAM_KEY, groupName);
        List<StreamEventRecord> records = redisStreamClient.readGroup(
                RedisStreamConstants.DISPATCH_STREAM_KEY, groupName, "consumer-1", 10, Duration.ZERO);
        assertThat(records).hasSize(1);
        assertThat(records.get(0).message().eventId()).isEqualTo(eventId);
    }

    @Test
    void respectsBoundedBatchSizeAndRetryScheduling() {
        requirePublisherBean();
        Instant base = Instant.now().minusSeconds(60);
        UUID firstId = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        UUID thirdId = UUID.randomUUID();
        outboxEventRepository.insertIfAbsent(
                firstId, "ORDER", UUID.randomUUID(), "ORDER_PAYMENT_SUCCEEDED", "{\"i\":1}",
                OffsetDateTime.ofInstant(base, ZoneOffset.UTC));
        outboxEventRepository.insertIfAbsent(
                secondId, "ORDER", UUID.randomUUID(), "ORDER_PAYMENT_SUCCEEDED", "{\"i\":2}",
                OffsetDateTime.ofInstant(base.plusSeconds(1), ZoneOffset.UTC));
        outboxEventRepository.insertIfAbsent(
                thirdId, "ORDER", UUID.randomUUID(), "ORDER_PAYMENT_SUCCEEDED", "{\"i\":3}",
                OffsetDateTime.ofInstant(base.plusSeconds(2), ZoneOffset.UTC));

        Instant claimNow = base.plusSeconds(30);
        List<?> claimed = (List<?>) invokeMethod(
                outboxEventRepository,
                "claimPendingBatch",
                new Class<?>[]{String.class, int.class, Instant.class, Duration.class},
                "batch-worker", 2, claimNow, LEASE_DURATION);
        assertThat(claimed).hasSize(2);
        assertThat(invokeMethod(claimed.get(0), "id")).isEqualTo(firstId);
        assertThat(invokeMethod(claimed.get(1), "id")).isEqualTo(secondId);
        UUID firstLockToken = (UUID) invokeMethod(claimed.get(0), "lockToken");
        assertThat(firstLockToken).isNotNull();

        Instant retryAt = claimNow.plus(RETRY_DELAY);
        Boolean marked = (Boolean) invokeMethod(
                outboxEventRepository,
                "markRetryableFailure",
                new Class<?>[]{UUID.class, UUID.class, Instant.class, String.class},
                firstId, firstLockToken, retryAt, "temporary redis failure");
        assertThat(marked).isTrue();

        List<?> beforeRetryDue = (List<?>) invokeMethod(
                outboxEventRepository,
                "claimPendingBatch",
                new Class<?>[]{String.class, int.class, Instant.class, Duration.class},
                "batch-worker-2", 10, claimNow.plusSeconds(5), LEASE_DURATION);
        assertThat(beforeRetryDue).hasSize(1);
        assertThat(invokeMethod(beforeRetryDue.get(0), "id")).isEqualTo(thirdId);

        List<?> atRetryDue = (List<?>) invokeMethod(
                outboxEventRepository,
                "claimPendingBatch",
                new Class<?>[]{String.class, int.class, Instant.class, Duration.class},
                "batch-worker-3", 10, retryAt, LEASE_DURATION);
        assertThat(atRetryDue).hasSize(1);
        assertThat(invokeMethod(atRetryDue.get(0), "id")).isEqualTo(firstId);
    }

    private Object requirePublisherBean() {
        try {
            Class<?> publisherClass = Class.forName(PUBLISHER_CLASS);
            return applicationContext.getBean(publisherClass);
        } catch (ClassNotFoundException exception) {
            throw new AssertionError(PUBLISHER_CLASS + " is not implemented yet.", exception);
        }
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
}
