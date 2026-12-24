package com.tomatolive.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.payment.service.PaymentWebhookProcessingService;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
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
                "tomato.payment.webhook-secret=" + PaymentOutboxPostgresIT.TEST_WEBHOOK_SECRET,
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "spring.flyway.enabled=true"
        })
@Import(PaymentOutboxPostgresIT.FixedClockConfiguration.class)
class PaymentOutboxPostgresIT {

    static final String TEST_WEBHOOK_SECRET = "test-only-webhook-secret-for-outbox-contract";
    private static final String WEBHOOK_PATH = "/api/payments/webhook";
    private static final String STRIPE_SIGNATURE_HEADER = "Stripe-Signature";
    private static final String OUTBOX_AGGREGATE_TYPE = "ORDER";
    private static final String OUTBOX_EVENT_TYPE = "ORDER_PAYMENT_SUCCEEDED";
    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-24T07:00:00Z");
    private static final BigDecimal ORDER_TOTAL = new BigDecimal("448.25");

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

    private UUID orderId;

    @BeforeEach
    void seedOrder() {
        cleanTables();
        UUID customerUserId = UUID.randomUUID();
        UUID restaurantUserId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        orderId = UUID.randomUUID();

        insertUser(customerUserId, "outbox-customer@example.com", "CUSTOMER");
        insertUser(restaurantUserId, "outbox-restaurant@example.com", "RESTAURANT");
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                customerId,
                customerUserId,
                "Outbox Customer");
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, ?, ?)",
                restaurantId,
                restaurantUserId,
                "Outbox Bistro",
                17.40,
                78.50);
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, "
                        + "total_amount, delivery_latitude, delivery_longitude, "
                        + "idempotency_key, request_fingerprint) "
                        + "VALUES (?, ?, ?, 'PLACED', 'PENDING', ?, 17.385, 78.4867, ?, ?)",
                orderId,
                customerId,
                restaurantId,
                ORDER_TOTAL,
                "outbox-order-idem-1",
                "outbox-order-fp-1");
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
    void createsExactlyOneOutboxEventOnSuccessfulPayment() throws Exception {
        byte[] rawBody = eventJson("evt_ob_succ_1", "payment.succeeded", orderId, "pay_ob_succ_1", "448.25", "INR");

        ResponseEntity<String> response = postSigned(rawBody);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(countRows("outbox_events")).isEqualTo(1);

        UUID paymentId = jdbcTemplate.queryForObject(
                "SELECT id FROM payments WHERE order_id = ? AND status = 'SUCCEEDED'",
                UUID.class,
                orderId);
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT aggregate_type, aggregate_id, event_type, payload::text AS payload, "
                        + "status, attempts, next_attempt_at, locked_at, locked_by, last_error, "
                        + "created_at, published_at FROM outbox_events");

        assertThat(row.get("aggregate_type")).isEqualTo(OUTBOX_AGGREGATE_TYPE);
        assertThat(row.get("aggregate_id")).isEqualTo(orderId);
        assertThat(row.get("event_type")).isEqualTo(OUTBOX_EVENT_TYPE);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM orders WHERE id = ?",
                String.class,
                orderId)).isEqualTo("PLACED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE event_type = 'ORDER_READY_FOR_DISPATCH'",
                Integer.class)).isZero();
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat(row.get("attempts")).isEqualTo(0);
        assertThat(row.get("next_attempt_at")).isNotNull();
        assertThat(row.get("locked_at")).isNull();
        assertThat(row.get("locked_by")).isNull();
        assertThat(row.get("last_error")).isNull();
        assertThat(row.get("created_at")).isNotNull();
        assertThat(row.get("published_at")).isNull();

        String payloadText = (String) row.get("payload");
        assertThat(payloadText).doesNotContain(TEST_WEBHOOK_SECRET);
        JsonNode payload = objectMapper.readTree(payloadText);
        assertThat(payload.get("orderId").asText()).isEqualTo(orderId.toString());
        assertThat(payload.get("paymentId").asText()).isEqualTo(paymentId.toString());
        assertThat(payload.get("amount").decimalValue()).isEqualByComparingTo(ORDER_TOTAL);
        assertThat(payload.get("currency").asText()).isEqualTo("INR");
        assertThat(payload.get("provider").asText()).isEqualTo(PaymentWebhookProcessingService.PROVIDER_ID);
        assertThat(payload.get("providerReference").asText()).isEqualTo("pay_ob_succ_1");
    }

    @Test
    void createsNoOutboxEventOnFailedPayment() {
        byte[] rawBody = eventJson("evt_ob_fail_1", "payment.failed", orderId, "pay_ob_fail_1", "448.25", "INR");

        ResponseEntity<String> response = postSigned(rawBody);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderPaymentStatus(orderId)).isEqualTo("FAILED");
        assertThat(countRows("payments")).isEqualTo(1);
        assertThat(countRows("outbox_events")).isZero();
    }

    @Test
    void doesNotCreateDuplicateOutboxEventOnIdenticalSuccessfulReplay() {
        byte[] rawBody = eventJson("evt_ob_replay_1", "payment.succeeded", orderId, "pay_ob_replay_1", "448.25", "INR");

        assertThat(postSigned(rawBody).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(postSigned(rawBody).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(countRows("payments")).isEqualTo(1);
        assertThat(countRows("outbox_events")).isEqualTo(1);
    }

    @Test
    void createsExactlyOneOutboxEventWhenFailedPaymentIsFollowedBySuccessfulRetry() {
        byte[] failed = eventJson("evt_ob_retry_fail", "payment.failed", orderId, "pay_ob_retry_fail", "448.25", "INR");
        byte[] succeeded = eventJson("evt_ob_retry_succ", "payment.succeeded", orderId, "pay_ob_retry_succ", "448.25", "INR");

        assertThat(postSigned(failed).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(countRows("outbox_events")).isZero();

        assertThat(postSigned(succeeded).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
        assertThat(countRows("payments")).isEqualTo(2);
        assertThat(countRows("outbox_events")).isEqualTo(1);
    }

    @Test
    void createsNoAdditionalOutboxEventForConflictingEventIdReuse() {
        byte[] original = eventJson("evt_ob_col", "payment.succeeded", orderId, "pay_ob_col_1", "448.25", "INR");
        byte[] conflicting = eventJson("evt_ob_col", "payment.failed", orderId, "pay_ob_col_2", "100.00", "INR");

        assertThat(postSigned(original).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(postSigned(conflicting).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        assertThat(countRows("payments")).isEqualTo(1);
        assertThat(countRows("outbox_events")).isEqualTo(1);
    }

    @Test
    void createsNoOutboxEventOnAmountOrCurrencyMismatch() {
        byte[] badAmount = eventJson("evt_ob_bad_amt", "payment.succeeded", orderId, "pay_ob_bad_amt", "100.00", "INR");
        byte[] badCurrency = eventJson("evt_ob_bad_cur", "payment.succeeded", orderId, "pay_ob_bad_cur", "448.25", "USD");

        assertThat(postSigned(badAmount).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(postSigned(badCurrency).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        assertThat(orderPaymentStatus(orderId)).isEqualTo("PENDING");
        assertThat(countRows("payments")).isZero();
        assertThat(countRows("outbox_events")).isZero();
    }

    @Test
    void createsNoOutboxEventForUnknownOrder() {
        UUID unknownOrderId = UUID.randomUUID();
        byte[] rawBody = eventJson("evt_ob_unknown", "payment.succeeded", unknownOrderId, "pay_ob_unknown", "448.25", "INR");

        assertThat(postSigned(rawBody).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(orderPaymentStatus(orderId)).isEqualTo("PENDING");
        assertThat(countRows("payments")).isZero();
        assertThat(countRows("outbox_events")).isZero();
    }

    @Test
    void rollsBackPaymentOrderStateAndWebhookEventWhenOutboxInsertFails() {
        createFailingInsertTrigger("outbox_events", "trg_fail_outbox_insert_test", "fn_fail_outbox_insert_test");
        try {
            byte[] rawBody = eventJson("evt_ob_rb", "payment.succeeded", orderId, "pay_ob_rb", "448.25", "INR");

            ResponseEntity<String> response = postSigned(rawBody);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody()).contains("\"code\":\"INTERNAL_ERROR\"");
        } finally {
            dropFailingTrigger("outbox_events", "trg_fail_outbox_insert_test", "fn_fail_outbox_insert_test");
        }

        assertThat(countRows("outbox_events")).isZero();
        assertThat(countRows("payments")).isZero();
        assertThat(countRows("payment_webhook_events")).isZero();
        assertThat(orderPaymentStatus(orderId)).isEqualTo("PENDING");
    }

    @Test
    void createsExactlyOneOutboxEventForConcurrentDuplicateSuccessfulDelivery() throws Exception {
        byte[] rawBody = eventJson("evt_ob_conc_dup", "payment.succeeded", orderId, "pay_ob_conc_dup", "448.25", "INR");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<ResponseEntity<String>> first = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return postSigned(rawBody);
            });
            Future<ResponseEntity<String>> second = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return postSigned(rawBody);
            });

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            assertThat(first.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(second.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
        assertThat(countRows("payment_webhook_events")).isEqualTo(1);
        assertThat(countRows("payments")).isEqualTo(1);
        assertThat(countRows("outbox_events")).isEqualTo(1);
    }

    @Test
    void createsAtMostOneOutboxEventForConcurrentDistinctSuccessfulEventsForSameOrder() throws Exception {
        byte[] firstEvent = eventJson("evt_ob_race_a", "payment.succeeded", orderId, "pay_ob_race_a", "448.25", "INR");
        byte[] secondEvent = eventJson("evt_ob_race_b", "payment.succeeded", orderId, "pay_ob_race_b", "448.25", "INR");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<ResponseEntity<String>> first = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return postSigned(firstEvent);
            });
            Future<ResponseEntity<String>> second = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return postSigned(secondEvent);
            });

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<HttpStatus> statuses = List.of(
                    HttpStatus.valueOf(first.get(30, TimeUnit.SECONDS).getStatusCode().value()),
                    HttpStatus.valueOf(second.get(30, TimeUnit.SECONDS).getStatusCode().value()));
            assertThat(statuses).containsExactlyInAnyOrder(HttpStatus.OK, HttpStatus.CONFLICT);
        }

        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
        assertThat(countRows("payment_webhook_events")).isEqualTo(1);
        assertThat(countRows("payments")).isEqualTo(1);
        assertThat(countRows("outbox_events")).isEqualTo(1);
    }

    private void insertUser(UUID id, String email, String role) {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)",
                id,
                email,
                "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu",
                role);
    }

    private void createFailingInsertTrigger(String table, String triggerName, String functionName) {
        jdbcTemplate.execute("""
                CREATE FUNCTION %s()
                RETURNS trigger
                LANGUAGE plpgsql
                AS $$
                BEGIN
                    RAISE EXCEPTION 'forced outbox failure' USING ERRCODE = '23514';
                END;
                $$
                """.formatted(functionName));
        jdbcTemplate.execute("""
                CREATE TRIGGER %s
                BEFORE INSERT ON %s
                FOR EACH ROW
                EXECUTE FUNCTION %s()
                """.formatted(triggerName, table, functionName));
    }

    private void dropFailingTrigger(String table, String triggerName, String functionName) {
        jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + triggerName + " ON " + table);
        jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + functionName + "()");
    }

    private String orderPaymentStatus(UUID targetOrderId) {
        return jdbcTemplate.queryForObject(
                "SELECT payment_status FROM orders WHERE id = ?",
                String.class,
                targetOrderId);
    }

    private int countRows(String table) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        assertThat(count).isNotNull();
        return count;
    }

    private byte[] eventJson(
            String eventId,
            String eventType,
            UUID targetOrderId,
            String providerReference,
            String amount,
            String currency) {
        return """
                {"eventId":"%s","eventType":"%s","orderId":"%s","providerReference":"%s","amount":%s,"currency":"%s"}
                """.formatted(eventId, eventType, targetOrderId, providerReference, amount, currency)
                .getBytes(StandardCharsets.UTF_8);
    }

    private ResponseEntity<String> postSigned(byte[] rawBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(STRIPE_SIGNATURE_HEADER, signatureHeader(TEST_WEBHOOK_SECRET, rawBody));
        return restTemplate.exchange(
                WEBHOOK_PATH,
                HttpMethod.POST,
                new HttpEntity<>(rawBody, headers),
                String.class);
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
