package com.tomatolive.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;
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
                "tomato.security.jwt-secret=test-only-jwt-secret-value-at-least-32-bytes",
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=" + EvaluatorPaymentWebhookPostgresIT.TEST_WEBHOOK_SECRET,
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "spring.flyway.enabled=true"
        })
@Import(EvaluatorPaymentWebhookPostgresIT.FixedClockConfiguration.class)
class EvaluatorPaymentWebhookPostgresIT {

    static final String TEST_WEBHOOK_SECRET = "test-only-evaluator-pg-webhook-secret";
    private static final String WEBHOOK_PATH = "/api/payments/webhook";
    private static final String X_SIGNATURE_HEADER = "X-Signature";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T17:00:00Z");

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

    private UUID orderId;

    @BeforeEach
    void seedOrder() {
        cleanTables();
        UUID restaurantUserId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        UUID customerUserId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        orderId = UUID.randomUUID();

        insertUser(restaurantUserId, "eval-wh-rest@example.com", "RESTAURANT");
        insertUser(customerUserId, "eval-wh-cust@example.com", "CUSTOMER");
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, ?, ?)",
                restaurantId, restaurantUserId, "Eval Kitchen", 17.40, 78.50);
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                customerId, customerUserId, "Eval Customer");

        OffsetDateTime now = OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC);
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total_amount, "
                        + "currency, delivery_latitude, delivery_longitude, idempotency_key, request_fingerprint, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'PLACED', 'PENDING', ?, 'INR', 17.42, 78.52, ?, ?, ?, ?)",
                orderId, customerId, restaurantId, new BigDecimal("499.00"),
                "idem-" + orderId, "fp-" + orderId, now, now);
    }

    @AfterEach
    void cleanTables() {
        jdbcTemplate.execute("DELETE FROM outbox_events");
        jdbcTemplate.execute("DELETE FROM payment_webhook_events");
        jdbcTemplate.execute("DELETE FROM payments");
        jdbcTemplate.execute("DELETE FROM order_status_history");
        jdbcTemplate.execute("DELETE FROM order_items");
        jdbcTemplate.execute("DELETE FROM orders");
        jdbcTemplate.execute("DELETE FROM customers");
        jdbcTemplate.execute("DELETE FROM restaurants");
        jdbcTemplate.execute("DELETE FROM users");
    }

    @Test
    void persistsEvaluatorWebhookOnceAndTreatsDuplicateEventIdAsIdempotent() {
        byte[] rawBody = ("""
                {"id":"evt_eval_pg_1","type":"payment.succeeded","data":{"order_id":"%s","amount":499.00}}
                """.formatted(orderId)).getBytes(StandardCharsets.UTF_8);
        String header = sign(rawBody);

        ResponseEntity<String> first = postWebhook(rawBody, header);
        ResponseEntity<String> duplicate = postWebhook(rawBody, header);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT payment_status FROM orders WHERE id = ?", String.class, orderId))
                .isEqualTo("SUCCEEDED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class, orderId))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_webhook_events WHERE event_id = ?", Integer.class, "evt_eval_pg_1"))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'ORDER_PAYMENT_SUCCEEDED'",
                Integer.class,
                orderId))
                .isEqualTo(1);
    }

    @Test
    void rejectsEvaluatorWebhookWhenAmountDoesNotMatchPersistedOrderTotal() throws Exception {
        byte[] rawBody = ("""
                {"id":"evt_eval_mismatch","type":"payment.succeeded","data":{"order_id":"%s","amount":1.00}}
                """.formatted(orderId)).getBytes(StandardCharsets.UTF_8);

        ResponseEntity<String> response = postWebhook(rawBody, sign(rawBody));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("code").asText()).isEqualTo("PAYMENT_AMOUNT_MISMATCH");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT payment_status FROM orders WHERE id = ?", String.class, orderId))
                .isEqualTo("PENDING");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class, orderId))
                .isZero();
    }

    @Test
    void rejectsSuccessfulPaymentWebhookForCancelledOrderAndRollsBackMutations() throws Exception {
        jdbcTemplate.update("UPDATE orders SET status = 'CANCELLED' WHERE id = ?", orderId);
        byte[] rawBody = ("""
                {"id":"evt_eval_cancelled","type":"payment.succeeded","data":{"order_id":"%s","amount":499.00}}
                """.formatted(orderId)).getBytes(StandardCharsets.UTF_8);

        ResponseEntity<String> response = postWebhook(rawBody, sign(rawBody));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("status").asInt()).isEqualTo(409);
        assertThat(json.get("error").asText()).isEqualTo("CONFLICT");
        assertThat(json.get("code").asText()).isEqualTo("ORDER_CANCELLED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM orders WHERE id = ?", String.class, orderId))
                .isEqualTo("CANCELLED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT payment_status FROM orders WHERE id = ?", String.class, orderId))
                .isEqualTo("PENDING");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class, orderId))
                .isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_webhook_events WHERE event_id = ?", Integer.class, "evt_eval_cancelled"))
                .isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ?", Integer.class, orderId))
                .isZero();
    }

    private ResponseEntity<String> postWebhook(byte[] rawBody, String signatureHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(X_SIGNATURE_HEADER, signatureHeader);
        return restTemplate.exchange(WEBHOOK_PATH, HttpMethod.POST, new HttpEntity<>(rawBody, headers), String.class);
    }

    private void insertUser(UUID id, String email, String role) {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)",
                id, email, "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu", role);
    }

    private String sign(byte[] rawBody) {
        long timestamp = FIXED_NOW.getEpochSecond();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(TEST_WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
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
