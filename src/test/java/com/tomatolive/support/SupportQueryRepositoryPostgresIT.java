package com.tomatolive.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import com.tomatolive.support.repository.SupportFacts.DispatchSupportFacts;
import com.tomatolive.support.repository.SupportFacts.OrderSupportFacts;
import com.tomatolive.support.repository.SupportFacts.RiderSupportFacts;
import com.tomatolive.support.repository.SupportQueryRepository;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@Tag("postgres")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+")
@SpringBootTest(
        properties = {
                "tomato.security.jwt-secret=test-only-jwt-secret-value-at-least-32-bytes",
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "spring.flyway.enabled=true"
        })
class SupportQueryRepositoryPostgresIT {

    private static final Instant BASE = Instant.parse("2026-12-25T10:00:00Z");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        String url = IdentitySchemaPostgresIT.validateTestDbUrl(requireEnv("TEST_DB_URL"));
        String username = requireEnv("TEST_DB_USERNAME");
        String password = requireEnv("TEST_DB_PASSWORD");
        registry.add("tomato.database.url", () -> url);
        registry.add("tomato.database.username", () -> username);
        registry.add("tomato.database.password", () -> password);
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SupportQueryRepository repository;

    private UUID customerId;
    private UUID customerUserId;
    private UUID restaurantId;
    private UUID riderOneId;
    private UUID riderTwoId;

    @BeforeEach
    void seed() {
        cleanTables();
        customerUserId = UUID.randomUUID();
        UUID restUserId = UUID.randomUUID();
        UUID riderOneUserId = UUID.randomUUID();
        UUID riderTwoUserId = UUID.randomUUID();
        customerId = UUID.randomUUID();
        restaurantId = UUID.randomUUID();
        riderOneId = UUID.randomUUID();
        riderTwoId = UUID.randomUUID();

        insertUser(customerUserId, "sup-cust@example.com", "CUSTOMER");
        insertUser(restUserId, "sup-rest@example.com", "RESTAURANT");
        insertUser(riderOneUserId, "sup-r1@example.com", "RIDER");
        insertUser(riderTwoUserId, "sup-r2@example.com", "RIDER");

        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, 'Support Customer')",
                customerId, customerUserId);
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, 'Support Bistro', 17.40, 78.50)",
                restaurantId, restUserId);
        jdbcTemplate.update(
                "INSERT INTO riders (id, user_id, name, capacity, available, last_latitude, last_longitude, location_updated_at) "
                        + "VALUES (?, ?, 'Rider One', 2, TRUE, 17.41, 78.51, ?)",
                riderOneId, riderOneUserId, utc(BASE.minusSeconds(120)));
        jdbcTemplate.update(
                "INSERT INTO riders (id, user_id, name, capacity, available, last_latitude, last_longitude, location_updated_at) "
                        + "VALUES (?, ?, 'Rider Two', 2, TRUE, 17.42, 78.52, ?)",
                riderTwoId, riderTwoUserId, utc(BASE.minusSeconds(10)));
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
    void returnsPersistedOrderRiderAndDispatchFactsWithoutFabricatingMissingData() {
        UUID orderId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total_amount, "
                        + "delivery_latitude, delivery_longitude, idempotency_key, request_fingerprint, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'READY', 'SUCCEEDED', 250.00, 17.43, 78.53, ?, ?, ?, ?)",
                orderId, customerId, restaurantId, "sup-key-1", "fp-1", utc(BASE.minusSeconds(600)), utc(BASE.minusSeconds(180)));
        jdbcTemplate.update(
                "INSERT INTO order_status_history (id, order_id, from_status, to_status, changed_by_user_id, occurred_at) "
                        + "VALUES (?, ?, 'ACCEPTED', 'READY', ?, ?)",
                UUID.randomUUID(), orderId, customerUserId, utc(BASE.minusSeconds(180)));

        OrderSupportFacts order = repository.findOrderSupportFacts(orderId).orElseThrow();
        assertThat(order.orderId()).isEqualTo(orderId);
        assertThat(order.customerId()).isEqualTo(customerId);
        assertThat(order.status()).isEqualTo("READY");
        assertThat(order.paymentStatus()).isEqualTo("SUCCEEDED");
        assertThat(order.createdAt()).isEqualTo(BASE.minusSeconds(600));
        assertThat(order.lastStatusChangedAt()).isEqualTo(BASE.minusSeconds(180));
        assertThat(order.restaurantLatitude()).isEqualTo(17.40);
        assertThat(order.restaurantLongitude()).isEqualTo(78.50);
        assertThat(order.deliveryLatitude()).isEqualTo(17.43);
        assertThat(order.deliveryLongitude()).isEqualTo(78.53);

        RiderSupportFacts unassigned = repository.findRiderSupportFacts(orderId);
        assertThat(unassigned.riderAssigned()).isFalse();
        assertThat(unassigned.riderId()).isNull();
        assertThat(unassigned.latitude()).isNull();

        UUID expiredOfferId = UUID.randomUUID();
        UUID acceptedOfferId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO dispatch_offers (id, order_id, rider_id, status, distance_meters, created_at, expires_at, responded_at) "
                        + "VALUES (?, ?, ?, 'EXPIRED', 350.00, ?, ?, ?)",
                expiredOfferId, orderId, riderOneId, utc(BASE.minusSeconds(150)), utc(BASE.minusSeconds(120)), utc(BASE.minusSeconds(120)));
        jdbcTemplate.update(
                "INSERT INTO dispatch_offers (id, order_id, rider_id, status, distance_meters, created_at, expires_at, responded_at) "
                        + "VALUES (?, ?, ?, 'ACCEPTED', 420.00, ?, ?, ?)",
                acceptedOfferId, orderId, riderTwoId, utc(BASE.minusSeconds(60)), utc(BASE.minusSeconds(30)), utc(BASE.minusSeconds(45)));
        jdbcTemplate.update(
                "INSERT INTO rider_assignments (id, order_id, rider_id, offer_id, status, assigned_at) "
                        + "VALUES (?, ?, ?, ?, 'ACTIVE', ?)",
                UUID.randomUUID(), orderId, riderTwoId, acceptedOfferId, utc(BASE.minusSeconds(45)));

        RiderSupportFacts assigned = repository.findRiderSupportFacts(orderId);
        assertThat(assigned.riderAssigned()).isTrue();
        assertThat(assigned.riderId()).isEqualTo(riderTwoId);
        assertThat(assigned.assignmentStatus()).isEqualTo("ACTIVE");
        assertThat(assigned.latitude()).isEqualTo(17.42);
        assertThat(assigned.longitude()).isEqualTo(78.52);
        assertThat(assigned.locationUpdatedAt()).isEqualTo(BASE.minusSeconds(10));

        DispatchSupportFacts dispatch = repository.findDispatchSupportFacts(orderId);
        assertThat(dispatch.totalOffers()).isEqualTo(2);
        assertThat(dispatch.expiredOffers()).isEqualTo(1);
        assertThat(dispatch.acceptedOffers()).isEqualTo(1);
        assertThat(dispatch.pendingOffers()).isZero();
        assertThat(dispatch.hasRetried()).isTrue();
        assertThat(dispatch.latestOfferStatus()).isEqualTo("ACCEPTED");
    }

    @Test
    void returnsEmptyOrderFactsAndZeroDispatchCountsForUnknownOrder() {
        UUID unknown = UUID.randomUUID();
        assertThat(repository.findOrderSupportFacts(unknown)).isEmpty();
        assertThat(repository.findRiderSupportFacts(unknown).riderAssigned()).isFalse();
        DispatchSupportFacts dispatch = repository.findDispatchSupportFacts(unknown);
        assertThat(dispatch.totalOffers()).isZero();
        assertThat(dispatch.hasRetried()).isFalse();
        assertThat(dispatch.latestOfferStatus()).isNull();
    }

    private void insertUser(UUID id, String email, String role) {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)",
                id, email, "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu", role);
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
}
