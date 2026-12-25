package com.tomatolive.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomatolive.dispatch.service.DispatchService;
import com.tomatolive.shared.config.RedisConnectivityIT;
import com.tomatolive.shared.messaging.DispatchStreamConsumer;
import com.tomatolive.shared.messaging.OutboxDispatchPublisher;
import com.tomatolive.shared.messaging.RedisStreamClient;
import com.tomatolive.shared.messaging.RedisStreamConstants;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import com.tomatolive.shared.persistence.OutboxEventRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@Tag("postgres")
@Tag("redis")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+")
@EnabledIfEnvironmentVariable(named = "TEST_REDIS_HOST", matches = ".+")
@SpringBootTest(
        properties = {
                "tomato.security.jwt-secret=test-only-jwt-secret-value-at-least-32-bytes",
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.dispatch.max-radius-meters=5000",
                "spring.flyway.enabled=true"
        })
@Import(DispatchRecoveryPostgresIT.MutableClockConfiguration.class)
class DispatchRecoveryPostgresIT {

    private static final Instant BASE_INSTANT = Instant.parse("2026-12-25T06:00:00Z");
    private static final double RESTAURANT_LAT = 17.400;
    private static final double RESTAURANT_LNG = 78.500;
    private static final double NEAR_LAT = 17.405;
    private static final double NEAR_LNG = 78.505;
    private static final double FAR_LAT = 17.600;
    private static final double FAR_LNG = 78.700;

    static class MutableClock extends Clock {

        private final AtomicReference<Instant> current = new AtomicReference<>(BASE_INSTANT);

        void setInstant(Instant instant) {
            current.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @TestConfiguration
    static class MutableClockConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock();
        }
    }

    @DynamicPropertySource
    static void configureInfrastructure(DynamicPropertyRegistry registry) {
        String dbUrl = IdentitySchemaPostgresIT.validateTestDbUrl(requireEnv("TEST_DB_URL"));
        String dbUser = requireEnv("TEST_DB_USERNAME");
        String dbPass = requireEnv("TEST_DB_PASSWORD");
        String redisHost = RedisConnectivityIT.validateTestRedisHost(requireEnv("TEST_REDIS_HOST"));
        String redisPort = requireEnv("TEST_REDIS_PORT");
        String redisDb = optionalEnv("TEST_REDIS_DATABASE", "0");
        String redisTimeout = optionalEnv("TEST_REDIS_TIMEOUT_SECONDS", "5");
        String redisPass = System.getenv("TEST_REDIS_PASSWORD");

        registry.add("tomato.database.url", () -> dbUrl);
        registry.add("tomato.database.username", () -> dbUser);
        registry.add("tomato.database.password", () -> dbPass);
        registry.add("tomato.redis.host", () -> redisHost);
        registry.add("tomato.redis.port", () -> redisPort);
        registry.add("tomato.redis.database", () -> redisDb);
        registry.add("tomato.redis.timeout-seconds", () -> redisTimeout);
        if (redisPass != null && !redisPass.isBlank()) {
            registry.add("tomato.redis.password", () -> redisPass);
        }
    }

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private OutboxDispatchPublisher outboxDispatchPublisher;

    @Autowired
    private RedisStreamClient redisStreamClient;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MutableClock clock;

    private String consumerGroup;
    private UUID restaurantId;
    private UUID customerId;

    @BeforeEach
    void setUp() {
        clock.setInstant(BASE_INSTANT);
        consumerGroup = "recovery-group-" + UUID.randomUUID();
        cleanTables();
        UUID restaurantUserId = insertUser("recovery-rest-" + UUID.randomUUID() + "@example.com", "RESTAURANT");
        UUID customerUserId = insertUser("recovery-cust-" + UUID.randomUUID() + "@example.com", "CUSTOMER");
        restaurantId = UUID.randomUUID();
        customerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, ?, ?)",
                restaurantId, restaurantUserId, "Recovery Bistro", RESTAURANT_LAT, RESTAURANT_LNG);
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                customerId, customerUserId, "Recovery Customer");
    }

    @AfterEach
    void cleanTables() {
        jdbcTemplate.execute("DELETE FROM rider_assignments");
        jdbcTemplate.execute("DELETE FROM dispatch_offers");
        jdbcTemplate.execute("DELETE FROM outbox_events");
        jdbcTemplate.execute("DELETE FROM payment_webhook_events");
        jdbcTemplate.execute("DELETE FROM payments");
        jdbcTemplate.execute("DELETE FROM order_status_history");
        jdbcTemplate.execute("DELETE FROM order_items");
        jdbcTemplate.execute("DELETE FROM orders");
        jdbcTemplate.execute("DELETE FROM riders");
        jdbcTemplate.execute("DELETE FROM customers");
        jdbcTemplate.execute("DELETE FROM restaurants");
        jdbcTemplate.execute("DELETE FROM users");
    }

    @Test
    void recoversReadyPaidOrderWhenRiderLaterBecomesAvailableWithoutOrderStatusChange() {
        UUID orderId = insertReadyOrderWithOutbox("READY", "SUCCEEDED", BASE_INSTANT);
        UUID riderId = insertRider(false, NEAR_LAT, NEAR_LNG, BASE_INSTANT, 2, 0, 0);

        drainInitialDispatch(10);
        assertThat(outboxStatus(orderId)).isEqualTo("PUBLISHED");
        assertThat(offerCount(orderId)).isZero();

        jdbcTemplate.update("UPDATE riders SET available = TRUE, location_updated_at = ? WHERE id = ?",
                utc(BASE_INSTANT), riderId);

        runRecoveryCycle(10);

        assertThat(pendingOfferCount(orderId)).isEqualTo(1);
        assertThat(orderStatus(orderId)).isEqualTo("READY");
        assertThat(offeredRiderId(orderId)).isEqualTo(riderId);
    }

    @Test
    void recoversReadyPaidOrderRespectingOnlineFreshnessRadiusAndCapacity() {
        UUID orderId = insertReadyOrderWithOutbox("READY", "SUCCEEDED", BASE_INSTANT);
        UUID staleRiderId = insertRider(true, NEAR_LAT, NEAR_LNG, BASE_INSTANT.minusSeconds(61), 2, 0, 0);
        UUID farRiderId = insertRider(true, FAR_LAT, FAR_LNG, BASE_INSTANT, 2, 0, 0);
        UUID fullRiderId = insertRider(true, NEAR_LAT, NEAR_LNG, BASE_INSTANT, 1, 1, 0);

        drainInitialDispatch(10);
        assertThat(offerCount(orderId)).isZero();

        jdbcTemplate.update("UPDATE riders SET location_updated_at = ? WHERE id = ?",
                utc(BASE_INSTANT), staleRiderId);
        runRecoveryCycle(10);

        assertThat(pendingOfferCount(orderId)).isEqualTo(1);
        assertThat(offeredRiderId(orderId)).isEqualTo(staleRiderId);
        assertThat(offeredRiderId(orderId)).isNotEqualTo(farRiderId);
        assertThat(offeredRiderId(orderId)).isNotEqualTo(fullRiderId);
    }

    @Test
    void recoversReadyPaidOrderWhenOutOfRadiusRiderMovesWithinRadius() {
        UUID orderId = insertReadyOrderWithOutbox("READY", "SUCCEEDED", BASE_INSTANT);
        UUID riderId = insertRider(true, FAR_LAT, FAR_LNG, BASE_INSTANT, 2, 0, 0);

        drainInitialDispatch(10);
        assertThat(offerCount(orderId)).isZero();

        jdbcTemplate.update(
                "UPDATE riders SET last_latitude = ?, last_longitude = ?, location_updated_at = ? WHERE id = ?",
                NEAR_LAT, NEAR_LNG, utc(BASE_INSTANT), riderId);
        runRecoveryCycle(10);

        assertThat(pendingOfferCount(orderId)).isEqualTo(1);
        assertThat(offeredRiderId(orderId)).isEqualTo(riderId);
    }

    @Test
    void doesNotCreateDuplicateOfferWhenOrderAlreadyHasPendingOffer() {
        UUID orderId = insertReadyOrderWithOutbox("READY", "SUCCEEDED", BASE_INSTANT);
        insertRider(true, NEAR_LAT, NEAR_LNG, BASE_INSTANT, 2, 0, 0);
        insertRider(true, NEAR_LAT + 0.001, NEAR_LNG, BASE_INSTANT, 2, 0, 0);

        drainInitialDispatch(10);
        assertThat(pendingOfferCount(orderId)).isEqualTo(1);

        runRecoveryCycle(10);
        assertThat(pendingOfferCount(orderId)).isEqualTo(1);
        assertThat(offerCount(orderId)).isEqualTo(1);
    }

    @Test
    void doesNotRedispatchOrderWithActiveAssignment() {
        UUID orderId = insertReadyOrderWithOutbox("READY", "SUCCEEDED", BASE_INSTANT);
        UUID assignedRiderId = insertRider(true, NEAR_LAT, NEAR_LNG, BASE_INSTANT, 2, 1, 0);
        insertRider(true, NEAR_LAT + 0.001, NEAR_LNG, BASE_INSTANT, 2, 0, 0);
        UUID offerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO dispatch_offers (id, order_id, rider_id, status, distance_meters, created_at, expires_at, responded_at) "
                        + "VALUES (?, ?, ?, 'ACCEPTED', 250.00, ?, ?, ?)",
                offerId, orderId, assignedRiderId, utc(BASE_INSTANT), utc(BASE_INSTANT.plusSeconds(30)), utc(BASE_INSTANT));
        jdbcTemplate.update(
                "INSERT INTO rider_assignments (id, order_id, rider_id, offer_id, status, assigned_at) "
                        + "VALUES (?, ?, ?, ?, 'ACTIVE', ?)",
                UUID.randomUUID(), orderId, assignedRiderId, offerId, utc(BASE_INSTANT));

        runRecoveryCycle(10);

        assertThat(pendingOfferCount(orderId)).isZero();
        assertThat(activeAssignmentCount(orderId)).isEqualTo(1);
    }

    @Test
    void doesNotRecoverCancelledOrIneligibleOrders() {
        UUID cancelledOrderId = insertReadyOrderWithOutbox("CANCELLED", "SUCCEEDED", BASE_INSTANT);
        UUID unpaidReadyOrderId = insertReadyOrderWithOutbox("READY", "PENDING", BASE_INSTANT);
        UUID placedPaidOrderId = insertReadyOrderWithOutbox("PLACED", "SUCCEEDED", BASE_INSTANT);
        insertRider(true, NEAR_LAT, NEAR_LNG, BASE_INSTANT, 2, 0, 0);

        runRecoveryCycle(10);

        assertThat(offerCount(cancelledOrderId)).isZero();
        assertThat(offerCount(unpaidReadyOrderId)).isZero();
        assertThat(offerCount(placedPaidOrderId)).isZero();
    }

    @Test
    void recoversOrderForNextEligibleRiderAfterPreviousOfferRejectedWithoutDuplicateActiveOffers() {
        UUID orderId = insertReadyOrderWithOutbox("READY", "SUCCEEDED", BASE_INSTANT);
        UUID firstRiderId = insertRider(true, NEAR_LAT, NEAR_LNG, BASE_INSTANT, 2, 0, 0);
        jdbcTemplate.update(
                "INSERT INTO dispatch_offers (id, order_id, rider_id, status, distance_meters, created_at, expires_at, responded_at) "
                        + "VALUES (?, ?, ?, 'REJECTED', 250.00, ?, ?, ?)",
                UUID.randomUUID(), orderId, firstRiderId, utc(BASE_INSTANT),
                utc(BASE_INSTANT.plusSeconds(30)), utc(BASE_INSTANT));

        drainInitialDispatch(10);
        assertThat(pendingOfferCount(orderId)).isZero();

        UUID secondRiderId = insertRider(true, NEAR_LAT + 0.002, NEAR_LNG, BASE_INSTANT, 2, 0, 0);
        runRecoveryCycle(10);

        assertThat(pendingOfferCount(orderId)).isEqualTo(1);
        assertThat(offeredRiderId(orderId)).isEqualTo(secondRiderId);
        assertThat(activeAssignmentCount(orderId)).isZero();
    }

    @Test
    void concurrentRecoveryCyclesProduceExactlyOnePendingOfferAndNoDoubleAssignment() throws Exception {
        UUID orderId = insertReadyOrderWithOutbox("READY", "SUCCEEDED", BASE_INSTANT);
        drainInitialDispatch(10);
        assertThat(offerCount(orderId)).isZero();

        insertRider(true, NEAR_LAT, NEAR_LNG, BASE_INSTANT, 2, 0, 0);
        insertRider(true, NEAR_LAT + 0.001, NEAR_LNG, BASE_INSTANT, 2, 0, 0);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting for start latch.");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(exception);
                    }
                    runRecoveryCycle(10);
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(pendingOfferCount(orderId)).isEqualTo(1);
        assertThat(activeAssignmentCount(orderId)).isZero();
    }

    @Test
    void recoversUndispatchedOrdersInBoundedBatchesAcrossSubsequentCycles() {
        List<UUID> orderIds = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            orderIds.add(insertReadyOrderWithOutbox("READY", "SUCCEEDED", BASE_INSTANT.plusSeconds(i)));
        }
        drainInitialDispatch(10);
        assertThat(totalPendingOffers()).isZero();

        clock.setInstant(BASE_INSTANT.plusSeconds(10));
        for (int i = 0; i < 4; i++) {
            insertRider(true, NEAR_LAT + (i * 0.001), NEAR_LNG, BASE_INSTANT.plusSeconds(10), 1, 0, 0);
        }

        runRecoveryCycle(2);
        assertThat(totalPendingOffers()).isEqualTo(2);

        runRecoveryCycle(2);
        assertThat(totalPendingOffers()).isEqualTo(4);
        for (UUID orderId : orderIds) {
            assertThat(pendingOfferCount(orderId)).isEqualTo(1);
        }
    }

    @Test
    void preventsBatchStarvationWhenOlderReadyOrdersHaveNoNearbyEligibleRiders() {
        UUID farRestaurantUserId = insertUser("far-rest-" + UUID.randomUUID() + "@example.com", "RESTAURANT");
        UUID farRestaurantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, ?, ?)",
                farRestaurantId, farRestaurantUserId, "Far Bistro", FAR_LAT, FAR_LNG);

        UUID olderStrandedOne = insertOrderForRestaurant(farRestaurantId, "READY", "SUCCEEDED", BASE_INSTANT.minusSeconds(20));
        UUID olderStrandedTwo = insertOrderForRestaurant(farRestaurantId, "READY", "SUCCEEDED", BASE_INSTANT.minusSeconds(10));
        UUID newerServable = insertReadyOrderWithOutbox("READY", "SUCCEEDED", BASE_INSTANT);
        UUID nearRiderId = insertRider(true, NEAR_LAT, NEAR_LNG, BASE_INSTANT, 1, 0, 0);

        runRecoveryCycle(1);

        assertThat(offerCount(olderStrandedOne)).isZero();
        assertThat(offerCount(olderStrandedTwo)).isZero();
        assertThat(pendingOfferCount(newerServable)).isEqualTo(1);
        assertThat(offeredRiderId(newerServable)).isEqualTo(nearRiderId);
    }

    private void drainInitialDispatch(int batchSize) {
        outboxDispatchPublisher.publishNextBatch(
                "recovery-test-worker",
                batchSize,
                Duration.ofSeconds(30),
                Duration.ofSeconds(5));
        DispatchStreamConsumer consumer = new DispatchStreamConsumer(redisStreamClient);
        consumer.consumeBatch(
                RedisStreamConstants.DISPATCH_STREAM_KEY,
                consumerGroup,
                "recovery-test-consumer",
                batchSize,
                Duration.ZERO,
                Duration.ofSeconds(60),
                dispatchService::handleStreamEvent);
    }

    private void runRecoveryCycle(int batchSize) {
        dispatchService.recoverUndispatchedOrders(batchSize);
    }

    private UUID insertReadyOrderWithOutbox(String status, String paymentStatus, Instant createdAt) {
        return insertOrderForRestaurant(restaurantId, status, paymentStatus, createdAt);
    }

    private UUID insertOrderForRestaurant(
            UUID targetRestaurantId,
            String status,
            String paymentStatus,
            Instant createdAt) {
        UUID orderId = UUID.randomUUID();
        OffsetDateTime ts = utc(createdAt);
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total_amount, "
                        + "currency, delivery_latitude, delivery_longitude, idempotency_key, request_fingerprint, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 'INR', ?, ?, ?, ?, ?, ?)",
                orderId, customerId, targetRestaurantId, status, paymentStatus, new BigDecimal("250.00"),
                NEAR_LAT, NEAR_LNG, "idem-" + orderId, "fp-" + orderId, ts, ts);
        if ("READY".equals(status) && "SUCCEEDED".equals(paymentStatus)) {
            outboxEventRepository.insertIfAbsent(
                    UUID.randomUUID(),
                    "ORDER",
                    orderId,
                    "ORDER_READY_FOR_DISPATCH",
                    "{\"orderId\":\"" + orderId + "\",\"restaurantId\":\"" + targetRestaurantId + "\"}",
                    ts);
        }
        return orderId;
    }

    private UUID insertRider(
            boolean available,
            double latitude,
            double longitude,
            Instant locationUpdatedAt,
            int capacity,
            int activeAssignments,
            int reservedOffers) {
        UUID userId = insertUser("recovery-rider-" + UUID.randomUUID() + "@example.com", "RIDER");
        UUID riderId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO riders (id, user_id, name, capacity, active_assignments, reserved_offers, "
                        + "available, last_latitude, last_longitude, location_updated_at, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                riderId, userId, "Recovery Rider", capacity, activeAssignments, reservedOffers,
                available, latitude, longitude, utc(locationUpdatedAt), utc(BASE_INSTANT));
        return riderId;
    }

    private UUID insertUser(String email, String role) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)",
                id, email, "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu", role);
        return id;
    }

    private int offerCount(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ?", Integer.class, orderId);
    }

    private int pendingOfferCount(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'",
                Integer.class, orderId);
    }

    private int totalPendingOffers() {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE status = 'PENDING'", Integer.class);
    }

    private int activeAssignmentCount(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_assignments WHERE order_id = ? AND status = 'ACTIVE'",
                Integer.class, orderId);
    }

    private UUID offeredRiderId(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT rider_id FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'",
                UUID.class, orderId);
    }

    private String orderStatus(UUID orderId) {
        return jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId);
    }

    private String outboxStatus(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_events WHERE aggregate_id = ? AND event_type = 'ORDER_READY_FOR_DISPATCH'",
                String.class, orderId);
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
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
