package com.tomatolive.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@Tag("postgres")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=" + OrderStatusAndQueryPostgresIT.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=" + OrderStatusAndQueryPostgresIT.TEST_WEBHOOK_SECRET,
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "spring.flyway.enabled=true"
        })
@Import(OrderStatusAndQueryPostgresIT.FixedClockConfiguration.class)
class OrderStatusAndQueryPostgresIT {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    static final String TEST_WEBHOOK_SECRET = "test-only-webhook-secret-for-order-status";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T17:30:00Z");
    private static final BigDecimal ORDER_TOTAL = new BigDecimal("499.00");

    @TestConfiguration
    static class FixedClockConfiguration {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }
    }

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
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private UUID restaurantUserId;
    private UUID restaurantId;
    private UUID otherRestaurantUserId;
    private UUID customerUserId;
    private UUID customerId;
    private UUID otherCustomerUserId;
    private UUID riderUserId;
    private UUID riderId;
    private UUID otherRiderUserId;
    private UUID adminUserId;

    @BeforeEach
    void seedIdentities() {
        cleanTables();
        restaurantUserId = UUID.randomUUID();
        restaurantId = UUID.randomUUID();
        otherRestaurantUserId = UUID.randomUUID();
        UUID otherRestaurantId = UUID.randomUUID();
        customerUserId = UUID.randomUUID();
        customerId = UUID.randomUUID();
        otherCustomerUserId = UUID.randomUUID();
        UUID otherCustomerId = UUID.randomUUID();
        riderUserId = UUID.randomUUID();
        riderId = UUID.randomUUID();
        otherRiderUserId = UUID.randomUUID();
        UUID otherRiderId = UUID.randomUUID();
        adminUserId = UUID.randomUUID();

        insertUser(restaurantUserId, "status-rest@example.com", "RESTAURANT");
        insertUser(otherRestaurantUserId, "status-other-rest@example.com", "RESTAURANT");
        insertUser(customerUserId, "status-cust@example.com", "CUSTOMER");
        insertUser(otherCustomerUserId, "status-other-cust@example.com", "CUSTOMER");
        insertUser(riderUserId, "status-rider@example.com", "RIDER");
        insertUser(otherRiderUserId, "status-other-rider@example.com", "RIDER");
        insertUser(adminUserId, "status-admin@example.com", "ADMIN");

        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, 17.40, 78.50)",
                restaurantId, restaurantUserId, "Status Bistro");
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, 17.41, 78.51)",
                otherRestaurantId, otherRestaurantUserId, "Other Bistro");
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                customerId, customerUserId, "Status Customer");
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                otherCustomerId, otherCustomerUserId, "Other Customer");
        jdbcTemplate.update(
                "INSERT INTO riders (id, user_id, name, capacity, active_assignments, reserved_offers, available) "
                        + "VALUES (?, ?, ?, 2, 0, 0, TRUE)",
                riderId, riderUserId, "Status Rider");
        jdbcTemplate.update(
                "INSERT INTO riders (id, user_id, name, capacity, active_assignments, reserved_offers, available) "
                        + "VALUES (?, ?, ?, 2, 0, 0, TRUE)",
                otherRiderId, otherRiderUserId, "Other Rider");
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
    void persistsAcceptedReadyPickedUpAndDeliveredTransitionsWithHistoryAndReleasesRiderCapacity() throws Exception {
        UUID orderId = insertOrder("PLACED", "SUCCEEDED");
        String restToken = signJwt(restaurantUserId, "RESTAURANT");
        String riderToken = signJwt(riderUserId, "RIDER");

        JsonNode accepted = assertOkJson(postStatus(orderId, "ACCEPTED", restToken));
        assertThat(accepted.get("status").asText()).isEqualTo("ACCEPTED");
        assertThat(accepted.get("paymentStatus").asText()).isEqualTo("SUCCEEDED");
        assertThat(countOutboxEvents(orderId, "ORDER_READY_FOR_DISPATCH")).isZero();

        JsonNode ready = assertOkJson(postStatus(orderId, "READY", restToken));
        assertThat(ready.get("status").asText()).isEqualTo("READY");
        assertThat(countOutboxEvents(orderId, "ORDER_READY_FOR_DISPATCH")).isEqualTo(1);

        assertError(postStatus(orderId, "PICKED_UP", restToken), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assignActiveRider(orderId, riderId);

        JsonNode pickedUp = assertOkJson(postStatus(orderId, "PICKED_UP", riderToken));
        assertThat(pickedUp.get("status").asText()).isEqualTo("PICKED_UP");

        JsonNode delivered = assertOkJson(postStatus(orderId, "DELIVERED", riderToken));
        assertThat(delivered.get("status").asText()).isEqualTo("DELIVERED");

        assertThat(orderStatus(orderId)).isEqualTo("DELIVERED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT active_assignments FROM riders WHERE id = ?", Integer.class, riderId)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM rider_assignments WHERE order_id = ?", String.class, orderId))
                .isEqualTo("COMPLETED");
        assertThat(countHistoryRows(orderId)).isEqualTo(4);
    }

    @Test
    void convergesPaymentFirstAndReadyFirstToSingleDispatchOutboxEvent() throws Exception {
        String restToken = signJwt(restaurantUserId, "RESTAURANT");

        UUID paymentFirstOrder = insertOrder("PLACED", "PENDING");
        assertError(postStatus(paymentFirstOrder, "ACCEPTED", restToken), HttpStatus.CONFLICT, "PAYMENT_REQUIRED");
        assertError(postStatus(paymentFirstOrder, "READY", restToken), HttpStatus.CONFLICT, "INVALID_ORDER_TRANSITION");
        assertThat(sendPaymentSucceededWebhook(paymentFirstOrder, "evt_pf_1").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(countOutboxEvents(paymentFirstOrder, "ORDER_READY_FOR_DISPATCH")).isZero();
        assertOkJson(postStatus(paymentFirstOrder, "ACCEPTED", restToken));
        assertOkJson(postStatus(paymentFirstOrder, "READY", restToken));
        assertThat(countOutboxEvents(paymentFirstOrder, "ORDER_READY_FOR_DISPATCH")).isEqualTo(1);

        UUID readyFirstOrder = insertOrder("ACCEPTED", "PENDING");
        assertOkJson(postStatus(readyFirstOrder, "READY", restToken));
        assertThat(countOutboxEvents(readyFirstOrder, "ORDER_READY_FOR_DISPATCH")).isZero();
        assertThat(sendPaymentSucceededWebhook(readyFirstOrder, "evt_rf_1").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(countOutboxEvents(readyFirstOrder, "ORDER_READY_FOR_DISPATCH")).isEqualTo(1);
    }

    @Test
    void treatsRepeatedStatusRequestAsIdempotentWithoutDuplicateHistoryOrOutbox() throws Exception {
        UUID orderId = insertOrder("ACCEPTED", "SUCCEEDED");
        String restToken = signJwt(restaurantUserId, "RESTAURANT");

        assertOkJson(postStatus(orderId, "READY", restToken));
        assertOkJson(postStatus(orderId, "READY", restToken));

        assertThat(countHistoryRows(orderId)).isEqualTo(1);
        assertThat(countOutboxEvents(orderId, "ORDER_READY_FOR_DISPATCH")).isEqualTo(1);
    }

    @Test
    void rejectsRestaurantRequestForAlreadyCurrentUnauthorizedStatus() throws Exception {
        UUID orderId = insertOrder("DELIVERED", "SUCCEEDED");
        String restToken = signJwt(restaurantUserId, "RESTAURANT");

        assertError(postStatus(orderId, "DELIVERED", restToken), HttpStatus.FORBIDDEN, "FORBIDDEN");

        assertThat(orderStatus(orderId)).isEqualTo("DELIVERED");
        assertThat(countHistoryRows(orderId)).isZero();
        assertThat(countOutboxEvents(orderId, "ORDER_READY_FOR_DISPATCH")).isZero();
    }

    @Test
    void rejectsCrossRestaurantInvalidTransitionAndUnassignedRiderWithoutMutatingOrder() throws Exception {
        UUID orderId = insertOrder("PLACED", "SUCCEEDED");
        String restToken = signJwt(restaurantUserId, "RESTAURANT");
        String otherRestToken = signJwt(otherRestaurantUserId, "RESTAURANT");
        String riderToken = signJwt(riderUserId, "RIDER");

        assertError(postStatus(orderId, "READY", otherRestToken), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(postStatus(orderId, "READY", restToken), HttpStatus.CONFLICT, "INVALID_ORDER_TRANSITION");
        assertError(postStatus(orderId, "DELIVERED", restToken), HttpStatus.CONFLICT, "INVALID_ORDER_TRANSITION");
        assertError(postStatus(orderId, "PICKED_UP", riderToken), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(postStatus(UUID.randomUUID(), "READY", restToken), HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND");

        assertThat(orderStatus(orderId)).isEqualTo("PLACED");
        assertThat(countHistoryRows(orderId)).isZero();
        assertThat(countOutboxEvents(orderId, "ORDER_READY_FOR_DISPATCH")).isZero();
    }

    @Test
    void retrievesOrderWithPersistedDetailsAndEnforcesOwnershipPolicies() throws Exception {
        UUID orderId = insertOrder("READY", "SUCCEEDED");
        assignActiveRider(orderId, riderId);

        for (String allowedToken : List.of(
                signJwt(customerUserId, "CUSTOMER"),
                signJwt(restaurantUserId, "RESTAURANT"),
                signJwt(riderUserId, "RIDER"),
                signJwt(adminUserId, "ADMIN"))) {
            JsonNode json = assertOkJson(getJson("/api/orders/" + orderId, allowedToken));
            assertThat(json.get("id").asText()).isEqualTo(orderId.toString());
            assertThat(json.has("orderId")).isFalse();
            assertThat(json.get("customerId").asText()).isEqualTo(customerId.toString());
            assertThat(json.get("restaurantId").asText()).isEqualTo(restaurantId.toString());
            assertThat(json.get("status").asText()).isEqualTo("READY");
            assertThat(json.get("paymentStatus").asText()).isEqualTo("SUCCEEDED");
            assertThat(new BigDecimal(json.get("total").asText())).isEqualByComparingTo(ORDER_TOTAL);
            assertThat(json.has("totalAmount")).isFalse();
            assertThat(json.get("items")).hasSize(1);
        }

        assertError(getJson("/api/orders/" + orderId, signJwt(otherCustomerUserId, "CUSTOMER")),
                HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(getJson("/api/orders/" + orderId, signJwt(otherRestaurantUserId, "RESTAURANT")),
                HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(getJson("/api/orders/" + orderId, signJwt(otherRiderUserId, "RIDER")),
                HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(getJson("/api/orders/" + UUID.randomUUID(), signJwt(customerUserId, "CUSTOMER")),
                HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND");
    }

    @Test
    void serializesConcurrentStatusTransitionsWithoutDuplicateHistoryOrOutbox() throws Exception {
        UUID orderId = insertOrder("ACCEPTED", "SUCCEEDED");
        String restToken = signJwt(restaurantUserId, "RESTAURANT");

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<ResponseEntity<String>> first = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return postStatus(orderId, "READY", restToken);
            });
            Future<ResponseEntity<String>> second = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return postStatus(orderId, "READY", restToken);
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(first.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(second.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        assertThat(orderStatus(orderId)).isEqualTo("READY");
        assertThat(countHistoryRows(orderId)).isEqualTo(1);
        assertThat(countOutboxEvents(orderId, "ORDER_READY_FOR_DISPATCH")).isEqualTo(1);
    }

    private UUID insertOrder(String status, String paymentStatus) {
        UUID orderId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC);
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total_amount, "
                        + "currency, delivery_latitude, delivery_longitude, idempotency_key, request_fingerprint, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 'INR', 17.42, 78.52, ?, ?, ?, ?)",
                orderId, customerId, restaurantId, status, paymentStatus, ORDER_TOTAL,
                "idem-" + orderId, "fp-" + orderId, now, now);
        jdbcTemplate.update(
                "INSERT INTO order_items (id, order_id, item_name, quantity, unit_price, line_total) "
                        + "VALUES (?, ?, 'Masala Dosa', 1, ?, ?)",
                UUID.randomUUID(), orderId, ORDER_TOTAL, ORDER_TOTAL);
        return orderId;
    }

    private void assignActiveRider(UUID orderId, UUID targetRiderId) {
        UUID offerId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC);
        jdbcTemplate.update(
                "INSERT INTO dispatch_offers (id, order_id, rider_id, status, distance_meters, created_at, expires_at, responded_at) "
                        + "VALUES (?, ?, ?, 'ACCEPTED', 200.00, ?, ?, ?)",
                offerId, orderId, targetRiderId, now, now.plusSeconds(30), now);
        jdbcTemplate.update(
                "INSERT INTO rider_assignments (id, order_id, rider_id, offer_id, status, assigned_at) "
                        + "VALUES (?, ?, ?, ?, 'ACTIVE', ?)",
                UUID.randomUUID(), orderId, targetRiderId, offerId, now);
        jdbcTemplate.update("UPDATE riders SET active_assignments = active_assignments + 1 WHERE id = ?", targetRiderId);
    }

    private ResponseEntity<String> sendPaymentSucceededWebhook(UUID orderId, String eventId) {
        byte[] rawBody = ("""
                {"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":499.00}}
                """.formatted(eventId, orderId)).getBytes(StandardCharsets.UTF_8);
        long timestamp = FIXED_NOW.getEpochSecond();
        String signature;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(TEST_WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            signature = "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to sign test webhook.", exception);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Signature", signature);
        return restTemplate.exchange(
                "/api/payments/webhook", HttpMethod.POST, new HttpEntity<>(rawBody, headers), String.class);
    }

    private ResponseEntity<String> postStatus(UUID orderId, String status, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        return restTemplate.exchange(
                "/api/orders/" + orderId + "/status",
                HttpMethod.POST,
                new HttpEntity<>("{\"status\":\"" + status + "\"}", headers),
                String.class);
    }

    private ResponseEntity<String> getJson(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private JsonNode assertOkJson(ResponseEntity<String> response) throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return objectMapper.readTree(response.getBody());
    }

    private void assertError(ResponseEntity<String> response, HttpStatus expectedStatus, String expectedCode)
            throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(expectedStatus);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("status").asInt()).isEqualTo(expectedStatus.value());
        assertThat(json.get("code").asText()).isEqualTo(expectedCode);
    }

    private String orderStatus(UUID orderId) {
        return jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId);
    }

    private int countHistoryRows(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM order_status_history WHERE order_id = ?", Integer.class, orderId);
    }

    private int countOutboxEvents(UUID orderId, String eventType) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_type = 'ORDER' AND aggregate_id = ? "
                        + "AND event_type = ?",
                Integer.class, orderId, eventType);
    }

    private void insertUser(UUID id, String email, String role) {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)",
                id, email, "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu", role);
    }

    private String signJwt(UUID userId, String role) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(userId.toString())
                .claim("role", role)
                .issueTime(Date.from(FIXED_NOW))
                .expirationTime(Date.from(FIXED_NOW.plusSeconds(3600)))
                .build();
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(),
                claims);
        jwt.sign(new MACSigner(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return value;
    }
}
