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
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HexFormat;
import java.util.Map;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
                "tomato.security.jwt-secret=" + OrderReadinessPostgresIT.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=" + OrderReadinessPostgresIT.TEST_WEBHOOK_SECRET,
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "spring.flyway.enabled=true"
        })
@Import(OrderReadinessPostgresIT.FixedClockConfiguration.class)
class OrderReadinessPostgresIT {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    static final String TEST_WEBHOOK_SECRET = "test-only-webhook-secret-for-order-readiness";
    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-24T08:30:00Z");
    private static final BigDecimal ORDER_TOTAL = new BigDecimal("448.25");
    private static final String DISPATCH_EVENT_TYPE = "ORDER_READY_FOR_DISPATCH";
    private static final String PAYMENT_EVENT_TYPE = "ORDER_PAYMENT_SUCCEEDED";

    @TestConfiguration
    static class FixedClockConfiguration {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);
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
    private UUID riderUserId;

    @BeforeEach
    void seedIdentities() {
        cleanTables();
        restaurantUserId = UUID.randomUUID();
        restaurantId = UUID.randomUUID();
        otherRestaurantUserId = UUID.randomUUID();
        UUID otherRestaurantId = UUID.randomUUID();
        customerUserId = UUID.randomUUID();
        customerId = UUID.randomUUID();
        riderUserId = UUID.randomUUID();

        insertUser(restaurantUserId, "owner@example.com", "RESTAURANT");
        insertUser(otherRestaurantUserId, "other-owner@example.com", "RESTAURANT");
        insertUser(customerUserId, "ready-customer@example.com", "CUSTOMER");
        insertUser(riderUserId, "ready-rider@example.com", "RIDER");

        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, ?, ?)",
                restaurantId,
                restaurantUserId,
                "Ready Bistro",
                17.40,
                78.50);
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, ?, ?)",
                otherRestaurantId,
                otherRestaurantUserId,
                "Other Bistro",
                17.41,
                78.51);
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                customerId,
                customerUserId,
                "Ready Customer");
    }

    @AfterEach
    void cleanTables() {
        jdbcTemplate.execute("DELETE FROM outbox_events");
        jdbcTemplate.execute("DELETE FROM payment_webhook_events");
        jdbcTemplate.execute("DELETE FROM payments");
        jdbcTemplate.execute("DELETE FROM order_status_history");
        jdbcTemplate.execute("DELETE FROM order_items");
        jdbcTemplate.execute("DELETE FROM orders");
        jdbcTemplate.execute("DELETE FROM menu_items");
        jdbcTemplate.execute("DELETE FROM customers");
        jdbcTemplate.execute("DELETE FROM restaurants");
        jdbcTemplate.execute("DELETE FROM users");
    }

    @Test
    void transitionsPlacedPaidOrderToReadyAndCreatesSingleDispatchOutboxEvent() throws Exception {
        UUID orderId = insertOrder("PLACED", "SUCCEEDED", "ready-paid-1");

        ResponseEntity<String> response = postReady(orderId, signJwt(restaurantUserId, "RESTAURANT"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("orderId").asText()).isEqualTo(orderId.toString());
        assertThat(json.get("status").asText()).isEqualTo("READY");
        assertThat(json.get("paymentStatus").asText()).isEqualTo("SUCCEEDED");

        assertThat(orderStatus(orderId)).isEqualTo("READY");
        Map<String, Object> historyRow = jdbcTemplate.queryForMap(
                "SELECT from_status, to_status, changed_by_user_id FROM order_status_history "
                        + "WHERE order_id = ? AND to_status = 'READY'",
                orderId);
        assertThat(historyRow.get("from_status")).isEqualTo("PLACED");
        assertThat(historyRow.get("changed_by_user_id")).isEqualTo(restaurantUserId);

        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isEqualTo(1);
        Map<String, Object> outboxRow = jdbcTemplate.queryForMap(
                "SELECT aggregate_type, aggregate_id, event_type, payload::text AS payload, "
                        + "status, attempts, published_at FROM outbox_events WHERE event_type = ?",
                DISPATCH_EVENT_TYPE);
        assertThat(outboxRow.get("aggregate_type")).isEqualTo("ORDER");
        assertThat(outboxRow.get("aggregate_id")).isEqualTo(orderId);
        assertThat(outboxRow.get("status")).isEqualTo("PENDING");
        assertThat(outboxRow.get("attempts")).isEqualTo(0);
        assertThat(outboxRow.get("published_at")).isNull();

        JsonNode payload = objectMapper.readTree((String) outboxRow.get("payload"));
        assertThat(payload.get("orderId").asText()).isEqualTo(orderId.toString());
        assertThat(payload.get("restaurantId").asText()).isEqualTo(restaurantId.toString());
    }

    @Test
    void transitionsAcceptedPaidOrderToReadyAndCreatesSingleDispatchOutboxEvent() {
        UUID orderId = insertOrder("ACCEPTED", "SUCCEEDED", "ready-accepted-paid-1");

        ResponseEntity<String> response = postReady(orderId, signJwt(restaurantUserId, "RESTAURANT"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderStatus(orderId)).isEqualTo("READY");
        Map<String, Object> historyRow = jdbcTemplate.queryForMap(
                "SELECT from_status, to_status, changed_by_user_id FROM order_status_history "
                        + "WHERE order_id = ? AND to_status = 'READY'",
                orderId);
        assertThat(historyRow.get("from_status")).isEqualTo("ACCEPTED");
        assertThat(historyRow.get("changed_by_user_id")).isEqualTo(restaurantUserId);
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isEqualTo(1);
    }

    @Test
    void transitionsAcceptedPendingOrderToReadyWithoutDispatchEvent() {
        UUID orderId = insertOrder("ACCEPTED", "PENDING", "ready-accepted-pending-1");

        ResponseEntity<String> response = postReady(orderId, signJwt(restaurantUserId, "RESTAURANT"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderStatus(orderId)).isEqualTo("READY");
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isZero();
    }

    @Test
    void transitionsPlacedOrderToReadyWithoutDispatchEventWhenPaymentIsPending() {
        UUID orderId = insertOrder("PLACED", "PENDING", "ready-pending-1");

        ResponseEntity<String> response = postReady(orderId, signJwt(restaurantUserId, "RESTAURANT"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderStatus(orderId)).isEqualTo("READY");
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isZero();
    }

    @Test
    void transitionsPlacedOrderToReadyWithoutDispatchEventWhenPaymentIsFailed() {
        UUID orderId = insertOrder("PLACED", "FAILED", "ready-failed-1");

        ResponseEntity<String> response = postReady(orderId, signJwt(restaurantUserId, "RESTAURANT"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderStatus(orderId)).isEqualTo("READY");
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isZero();
    }

    @Test
    void rejectsCustomerAndRiderRolesWithForbidden() {
        UUID orderId = insertOrder("PLACED", "SUCCEEDED", "ready-rbac-1");

        ResponseEntity<String> customerResponse = postReady(orderId, signJwt(customerUserId, "CUSTOMER"));
        ResponseEntity<String> riderResponse = postReady(orderId, signJwt(riderUserId, "RIDER"));

        assertThat(customerResponse.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(riderResponse.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(orderStatus(orderId)).isEqualTo("PLACED");
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isZero();
    }

    @Test
    void rejectsUnauthenticatedRequestWithUnauthorized() {
        UUID orderId = insertOrder("PLACED", "SUCCEEDED", "ready-unauth-1");

        ResponseEntity<String> response = postReady(orderId, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(orderStatus(orderId)).isEqualTo("PLACED");
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isZero();
    }

    @Test
    void rejectsOtherRestaurantUserWithForbiddenAndDoesNotModifyOrder() {
        UUID orderId = insertOrder("PLACED", "SUCCEEDED", "ready-owner-1");

        ResponseEntity<String> response = postReady(orderId, signJwt(otherRestaurantUserId, "RESTAURANT"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(orderStatus(orderId)).isEqualTo("PLACED");
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isZero();
    }

    @Test
    void returnsNotFoundForUnknownOrder() {
        ResponseEntity<String> response = postReady(UUID.randomUUID(), signJwt(restaurantUserId, "RESTAURANT"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PICKED_UP", "DELIVERED", "CANCELLED"})
    void rejectsInvalidOrderTransitionsToReady(String initialStatus) {
        UUID orderId = insertOrder(initialStatus, "SUCCEEDED", "ready-invalid-" + initialStatus);

        ResponseEntity<String> response = postReady(orderId, signJwt(restaurantUserId, "RESTAURANT"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(orderStatus(orderId)).isEqualTo(initialStatus);
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isZero();
    }

    @Test
    void treatsRepeatedReadyRequestAsIdempotentWithoutDuplicateEventsOrHistory() {
        UUID orderId = insertOrder("PLACED", "SUCCEEDED", "ready-idem-1");
        String token = signJwt(restaurantUserId, "RESTAURANT");

        assertThat(postReady(orderId, token).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(postReady(orderId, token).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(orderStatus(orderId)).isEqualTo("READY");
        assertThat(countReadyHistory(orderId)).isEqualTo(1);
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isEqualTo(1);
    }

    @Test
    void producesAtMostOneDispatchEventForConcurrentReadyRequests() throws Exception {
        UUID orderId = insertOrder("PLACED", "SUCCEEDED", "ready-conc-1");
        String token = signJwt(restaurantUserId, "RESTAURANT");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<ResponseEntity<String>> first = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return postReady(orderId, token);
            });
            Future<ResponseEntity<String>> second = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return postReady(orderId, token);
            });

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            assertThat(first.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(second.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        assertThat(orderStatus(orderId)).isEqualTo("READY");
        assertThat(countReadyHistory(orderId)).isEqualTo(1);
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isEqualTo(1);
    }

    @Test
    void rollsBackOrderStatusAndHistoryWhenDispatchOutboxInsertFails() {
        UUID orderId = insertOrder("PLACED", "SUCCEEDED", "ready-rb-1");
        String sequenceName = "seq_ready_outbox_trigger_test";
        jdbcTemplate.execute("DROP SEQUENCE IF EXISTS " + sequenceName);
        jdbcTemplate.execute("CREATE SEQUENCE " + sequenceName + " START 1");
        jdbcTemplate.execute("""
                CREATE FUNCTION fn_fail_ready_outbox_test()
                RETURNS trigger
                LANGUAGE plpgsql
                AS $$
                BEGIN
                    PERFORM nextval('%s');
                    RAISE EXCEPTION 'forced dispatch outbox failure' USING ERRCODE = '23514';
                END;
                $$
                """.formatted(sequenceName));
        jdbcTemplate.execute("""
                CREATE TRIGGER trg_fail_ready_outbox_test
                BEFORE INSERT ON outbox_events
                FOR EACH ROW
                EXECUTE FUNCTION fn_fail_ready_outbox_test()
                """);
        try {
            ResponseEntity<String> response = postReady(orderId, signJwt(restaurantUserId, "RESTAURANT"));
            Boolean triggerInvoked = jdbcTemplate.queryForObject(
                    "SELECT is_called FROM " + sequenceName,
                    Boolean.class);

            assertThat(triggerInvoked).isTrue();
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody()).contains("\"code\":\"INTERNAL_ERROR\"");
        } finally {
            dropFailingTrigger("outbox_events", "trg_fail_ready_outbox_test", "fn_fail_ready_outbox_test");
            jdbcTemplate.execute("DROP SEQUENCE IF EXISTS " + sequenceName);
        }

        assertThat(orderStatus(orderId)).isEqualTo("PLACED");
        assertThat(countReadyHistory(orderId)).isZero();
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isZero();
    }

    @Test
    void emitsDispatchOutboxEventWhenPaymentSucceedsAfterOrderAlreadyReady() {
        UUID orderId = insertOrder("PLACED", "PENDING", "ready-then-pay-1");

        ResponseEntity<String> readyResponse = postReady(orderId, signJwt(restaurantUserId, "RESTAURANT"));
        assertThat(readyResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderStatus(orderId)).isEqualTo("READY");
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isZero();

        byte[] webhookBody = """
                {"eventId":"evt_after_ready_1","eventType":"payment.succeeded","orderId":"%s","providerReference":"pay_after_ready_1","amount":448.25,"currency":"INR"}
                """.formatted(orderId).getBytes(StandardCharsets.UTF_8);
        ResponseEntity<String> webhookResponse = postSignedWebhook(webhookBody);

        assertThat(webhookResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderStatus(orderId)).isEqualTo("READY");
        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
        assertThat(countOutboxByType(PAYMENT_EVENT_TYPE)).isEqualTo(1);
        assertThat(countOutboxByType(DISPATCH_EVENT_TYPE)).isEqualTo(1);
    }

    @Test
    void emitsSingleDispatchEventForSimultaneousReadyAndPaymentSuccess() throws Exception {
        String token = signJwt(restaurantUserId, "RESTAURANT");

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 5; round++) {
                UUID orderId = insertOrder("PLACED", "PENDING", "ready-pay-race-" + round);
                byte[] webhookBody = """
                        {"eventId":"evt_race_ready_%d","eventType":"payment.succeeded","orderId":"%s","providerReference":"pay_race_ready_%d","amount":448.25,"currency":"INR"}
                        """.formatted(round, orderId, round).getBytes(StandardCharsets.UTF_8);

                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch start = new CountDownLatch(1);

                Future<ResponseEntity<String>> readyFuture = executor.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return postReady(orderId, token);
                });
                Future<ResponseEntity<String>> paymentFuture = executor.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return postSignedWebhook(webhookBody);
                });

                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                start.countDown();

                assertThat(readyFuture.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(paymentFuture.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);

                assertThat(orderStatus(orderId)).isEqualTo("READY");
                assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
                assertThat(countReadyHistory(orderId)).isEqualTo(1);
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
                        Integer.class,
                        orderId,
                        PAYMENT_EVENT_TYPE)).isEqualTo(1);
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = ?",
                        Integer.class,
                        orderId,
                        DISPATCH_EVENT_TYPE)).isEqualTo(1);
            }
        }
    }

    private UUID insertOrder(String status, String paymentStatus, String idempotencyKey) {
        UUID orderId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, "
                        + "total_amount, delivery_latitude, delivery_longitude, "
                        + "idempotency_key, request_fingerprint) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 17.385, 78.4867, ?, ?)",
                orderId,
                customerId,
                restaurantId,
                status,
                paymentStatus,
                ORDER_TOTAL,
                idempotencyKey,
                "fp-" + idempotencyKey);
        return orderId;
    }

    private void insertUser(UUID id, String email, String role) {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)",
                id,
                email,
                "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu",
                role);
    }

    private String orderStatus(UUID orderId) {
        return jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId);
    }

    private String orderPaymentStatus(UUID orderId) {
        return jdbcTemplate.queryForObject("SELECT payment_status FROM orders WHERE id = ?", String.class, orderId);
    }

    private int countReadyHistory(UUID orderId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM order_status_history WHERE order_id = ? AND to_status = 'READY'",
                Integer.class,
                orderId);
        assertThat(count).isNotNull();
        return count;
    }

    private int countOutboxByType(String eventType) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE event_type = ?",
                Integer.class,
                eventType);
        assertThat(count).isNotNull();
        return count;
    }

    private void dropFailingTrigger(String table, String triggerName, String functionName) {
        jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + triggerName + " ON " + table);
        jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + functionName + "()");
    }

    private ResponseEntity<String> postReady(UUID orderId, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.setBearerAuth(bearerToken);
        }
        return restTemplate.exchange(
                "/api/orders/" + orderId + "/ready",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                String.class);
    }

    private ResponseEntity<String> postSignedWebhook(byte[] rawBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Stripe-Signature", signatureHeader(TEST_WEBHOOK_SECRET, rawBody));
        return restTemplate.exchange(
                "/api/payments/webhook",
                HttpMethod.POST,
                new HttpEntity<>(rawBody, headers),
                String.class);
    }

    private String signJwt(UUID userId, String role) {
        try {
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .subject(userId.toString())
                    .claim("role", role)
                    .issueTime(Date.from(FIXED_INSTANT.minusSeconds(10)))
                    .expirationTime(Date.from(FIXED_INSTANT.plusSeconds(3590)))
                    .build();
            JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.HS256)
                    .type(JOSEObjectType.JWT)
                    .build();
            SignedJWT signedJwt = new SignedJWT(header, claims);
            signedJwt.sign(new MACSigner(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
            return signedJwt.serialize();
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to sign test JWT.", exception);
        }
    }

    private String signatureHeader(String secret, byte[] rawBody) {
        long timestamp = FIXED_INSTANT.getEpochSecond();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to compute test HMAC-SHA256 signature.", exception);
        }
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return value;
    }
}
