package com.tomatolive.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
                "tomato.payment.webhook-secret=" + PaymentWebhookPersistencePostgresIT.TEST_WEBHOOK_SECRET,
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "spring.flyway.enabled=true"
        })
@Import(PaymentWebhookPersistencePostgresIT.FixedClockConfiguration.class)
class PaymentWebhookPersistencePostgresIT {

    static final String TEST_WEBHOOK_SECRET = "test-only-webhook-secret-for-postgres-persistence";
    private static final String WEBHOOK_PATH = "/api/payments/webhook";
    private static final String STRIPE_SIGNATURE_HEADER = "Stripe-Signature";
    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-24T06:00:00Z");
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
    private JdbcTemplate jdbcTemplate;

    private UUID customerId;
    private UUID restaurantId;
    private UUID orderId;

    @BeforeEach
    void seedOrder() {
        cleanTables();
        UUID customerUserId = UUID.randomUUID();
        UUID restaurantUserId = UUID.randomUUID();
        customerId = UUID.randomUUID();
        restaurantId = UUID.randomUUID();
        orderId = UUID.randomUUID();

        insertUser(customerUserId, "wh-customer@example.com", "CUSTOMER");
        insertUser(restaurantUserId, "wh-restaurant@example.com", "RESTAURANT");
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                customerId,
                customerUserId,
                "Webhook Customer");
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, ?, ?)",
                restaurantId,
                restaurantUserId,
                "Webhook Bistro",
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
                "wh-order-idem-1",
                "wh-order-fp-1");
    }

    @AfterEach
    void cleanTables() {
        jdbcTemplate.execute("DELETE FROM payment_webhook_events");
        jdbcTemplate.execute("DELETE FROM payments");
        jdbcTemplate.execute("DELETE FROM outbox_events");
        jdbcTemplate.execute("DELETE FROM order_status_history");
        jdbcTemplate.execute("DELETE FROM order_items");
        jdbcTemplate.execute("DELETE FROM orders");
        jdbcTemplate.execute("DELETE FROM menu_items");
        jdbcTemplate.execute("DELETE FROM customers");
        jdbcTemplate.execute("DELETE FROM restaurants");
        jdbcTemplate.execute("DELETE FROM users");
    }

    @Test
    void persistsValidPaymentSucceededEventAndMarksOrderPaidAtomically() {
        byte[] rawBody = eventJson("evt_succ_1", "payment.succeeded", orderId, "pay_succ_1", "448.25", "INR");

        ResponseEntity<String> response = postSigned(rawBody, TEST_WEBHOOK_SECRET);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(countRows("payment_webhook_events")).isEqualTo(1);
        assertThat(countRows("payments")).isEqualTo(1);

        Map<String, Object> eventRow = jdbcTemplate.queryForMap(
                "SELECT event_id, event_type, order_id, amount, payload_sha256, outcome, processed_at "
                        + "FROM payment_webhook_events WHERE event_id = ?",
                "evt_succ_1");
        assertThat(eventRow.get("event_type")).isEqualTo("payment.succeeded");
        assertThat(eventRow.get("order_id")).isEqualTo(orderId);
        assertThat((BigDecimal) eventRow.get("amount")).isEqualByComparingTo(ORDER_TOTAL);
        assertThat(eventRow.get("payload_sha256")).isEqualTo(sha256Hex(rawBody));
        assertThat(eventRow.get("outcome")).isEqualTo("PROCESSED");
        assertThat(eventRow.get("processed_at")).isNotNull();

        Map<String, Object> paymentRow = jdbcTemplate.queryForMap(
                "SELECT order_id, provider_reference, amount, currency, status FROM payments WHERE order_id = ?",
                orderId);
        assertThat(paymentRow.get("provider_reference")).isEqualTo("pay_succ_1");
        assertThat((BigDecimal) paymentRow.get("amount")).isEqualByComparingTo(ORDER_TOTAL);
        assertThat(paymentRow.get("currency")).isEqualTo("INR");
        assertThat(paymentRow.get("status")).isEqualTo("SUCCEEDED");
        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void persistsValidPaymentFailedEventAndMarksOrderFailedAtomically() {
        byte[] rawBody = eventJson("evt_fail_1", "payment.failed", orderId, "pay_fail_1", "448.25", "INR");

        ResponseEntity<String> response = postSigned(rawBody, TEST_WEBHOOK_SECRET);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(countRows("payment_webhook_events")).isEqualTo(1);
        assertThat(countRows("payments")).isEqualTo(1);

        Map<String, Object> eventRow = jdbcTemplate.queryForMap(
                "SELECT event_type, order_id, amount, payload_sha256, outcome, processed_at "
                        + "FROM payment_webhook_events WHERE event_id = ?",
                "evt_fail_1");
        assertThat(eventRow.get("event_type")).isEqualTo("payment.failed");
        assertThat(eventRow.get("order_id")).isEqualTo(orderId);
        assertThat((BigDecimal) eventRow.get("amount")).isEqualByComparingTo(ORDER_TOTAL);
        assertThat(eventRow.get("payload_sha256")).isEqualTo(sha256Hex(rawBody));
        assertThat(eventRow.get("outcome")).isEqualTo("PROCESSED");
        assertThat(eventRow.get("processed_at")).isNotNull();

        Map<String, Object> paymentRow = jdbcTemplate.queryForMap(
                "SELECT provider_reference, amount, currency, status FROM payments WHERE order_id = ?",
                orderId);
        assertThat(paymentRow.get("provider_reference")).isEqualTo("pay_fail_1");
        assertThat((BigDecimal) paymentRow.get("amount")).isEqualByComparingTo(ORDER_TOTAL);
        assertThat(paymentRow.get("currency")).isEqualTo("INR");
        assertThat(paymentRow.get("status")).isEqualTo("FAILED");
        assertThat(orderPaymentStatus(orderId)).isEqualTo("FAILED");
    }

    @Test
    void treatsDuplicateEventIdWithIdenticalPayloadAsIdempotent() {
        byte[] rawBody = eventJson("evt_dup_1", "payment.succeeded", orderId, "pay_dup_1", "448.25", "INR");

        ResponseEntity<String> first = postSigned(rawBody, TEST_WEBHOOK_SECRET);
        ResponseEntity<String> duplicate = postSigned(rawBody, TEST_WEBHOOK_SECRET);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(countRows("payment_webhook_events")).isEqualTo(1);
        assertThat(countRows("payments")).isEqualTo(1);
        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void rejectsEventIdReuseWithConflictingPayloadWithoutOverwritingOriginal() {
        byte[] original = eventJson("evt_collision", "payment.succeeded", orderId, "pay_orig", "448.25", "INR");
        byte[] conflicting = eventJson("evt_collision", "payment.failed", orderId, "pay_conflict", "100.00", "INR");

        ResponseEntity<String> first = postSigned(original, TEST_WEBHOOK_SECRET);
        ResponseEntity<String> collision = postSigned(conflicting, TEST_WEBHOOK_SECRET);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(collision.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(countRows("payment_webhook_events")).isEqualTo(1);
        assertThat(countRows("payments")).isEqualTo(1);

        Map<String, Object> eventRow = jdbcTemplate.queryForMap(
                "SELECT event_type, amount, payload_sha256, outcome FROM payment_webhook_events WHERE event_id = ?",
                "evt_collision");
        assertThat(eventRow.get("event_type")).isEqualTo("payment.succeeded");
        assertThat((BigDecimal) eventRow.get("amount")).isEqualByComparingTo(ORDER_TOTAL);
        assertThat(eventRow.get("payload_sha256")).isEqualTo(sha256Hex(original));
        assertThat(eventRow.get("outcome")).isEqualTo("PROCESSED");

        Map<String, Object> paymentRow = jdbcTemplate.queryForMap(
                "SELECT provider_reference, status FROM payments WHERE order_id = ?",
                orderId);
        assertThat(paymentRow.get("provider_reference")).isEqualTo("pay_orig");
        assertThat(paymentRow.get("status")).isEqualTo("SUCCEEDED");
        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void rejectsPaymentEventForUnknownOrderWithoutCreatingPaymentOrModifyingOrders() {
        UUID unknownOrderId = UUID.randomUUID();
        byte[] rawBody = eventJson("evt_unknown_order", "payment.succeeded", unknownOrderId, "pay_unknown", "448.25", "INR");

        ResponseEntity<String> response = postSigned(rawBody, TEST_WEBHOOK_SECRET);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(countRows("payments")).isZero();
        assertThat(orderPaymentStatus(orderId)).isEqualTo("PENDING");
    }

    @Test
    void doesNotDowngradeSucceededPaymentWithLateFailedEvent() {
        byte[] succeeded = eventJson("evt_win_succ", "payment.succeeded", orderId, "pay_win_succ", "448.25", "INR");
        byte[] failed = eventJson("evt_late_fail", "payment.failed", orderId, "pay_late_fail", "448.25", "INR");

        assertThat(postSigned(succeeded, TEST_WEBHOOK_SECRET).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> downgrade = postSigned(failed, TEST_WEBHOOK_SECRET);

        assertThat(downgrade.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
        Integer succeededCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ? AND status = 'SUCCEEDED' AND provider_reference = 'pay_win_succ'",
                Integer.class,
                orderId);
        assertThat(succeededCount).isEqualTo(1);
    }

    @Test
    void rejectsSecondSucceededPaymentForSameOrder() {
        byte[] first = eventJson("evt_succ_a", "payment.succeeded", orderId, "pay_succ_a", "448.25", "INR");
        byte[] second = eventJson("evt_succ_b", "payment.succeeded", orderId, "pay_succ_b", "448.25", "INR");

        assertThat(postSigned(first, TEST_WEBHOOK_SECRET).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> duplicate = postSigned(second, TEST_WEBHOOK_SECRET);

        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
        Integer succeededCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ? AND status = 'SUCCEEDED'",
                Integer.class,
                orderId);
        assertThat(succeededCount).isEqualTo(1);
        String survivingRef = jdbcTemplate.queryForObject(
                "SELECT provider_reference FROM payments WHERE order_id = ? AND status = 'SUCCEEDED'",
                String.class,
                orderId);
        assertThat(survivingRef).isEqualTo("pay_succ_a");
    }

    @Test
    void rejectsAmountMismatchWithoutMarkingOrderPaid() {
        byte[] mismatched = eventJson("evt_bad_amt", "payment.succeeded", orderId, "pay_bad_amt", "100.00", "INR");

        ResponseEntity<String> response = postSigned(mismatched, TEST_WEBHOOK_SECRET);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(countRows("payments")).isZero();
        assertThat(orderPaymentStatus(orderId)).isEqualTo("PENDING");
    }

    @Test
    void rejectsCurrencyMismatchWithoutMarkingOrderPaid() {
        byte[] mismatched = eventJson("evt_bad_cur", "payment.succeeded", orderId, "pay_bad_cur", "448.25", "USD");

        ResponseEntity<String> response = postSigned(mismatched, TEST_WEBHOOK_SECRET);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(countRows("payments")).isZero();
        assertThat(orderPaymentStatus(orderId)).isEqualTo("PENDING");
    }

    @Test
    void rollsBackWebhookEventPaymentAndOrderStateWhenPaymentInsertFails() {
        createFailingTrigger("payments", "INSERT", "trg_fail_payments_insert_test", "fn_fail_payments_insert_test");
        try {
            byte[] rawBody = eventJson("evt_rb_pay", "payment.succeeded", orderId, "pay_rb_pay", "448.25", "INR");

            ResponseEntity<String> response = postSigned(rawBody, TEST_WEBHOOK_SECRET);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody()).contains("\"code\":\"INTERNAL_ERROR\"");
        } finally {
            dropFailingTrigger("payments", "trg_fail_payments_insert_test", "fn_fail_payments_insert_test");
        }

        assertThat(countRows("payment_webhook_events")).isZero();
        assertThat(countRows("payments")).isZero();
        assertThat(orderPaymentStatus(orderId)).isEqualTo("PENDING");
    }

    @Test
    void rollsBackWebhookEventPaymentAndOrderStateWhenOrderUpdateFails() {
        createFailingTrigger("orders", "UPDATE", "trg_fail_orders_update_test", "fn_fail_orders_update_test");
        try {
            byte[] rawBody = eventJson("evt_rb_ord", "payment.succeeded", orderId, "pay_rb_ord", "448.25", "INR");

            ResponseEntity<String> response = postSigned(rawBody, TEST_WEBHOOK_SECRET);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody()).contains("\"code\":\"INTERNAL_ERROR\"");
        } finally {
            dropFailingTrigger("orders", "trg_fail_orders_update_test", "fn_fail_orders_update_test");
        }

        assertThat(countRows("payment_webhook_events")).isZero();
        assertThat(countRows("payments")).isZero();
        assertThat(orderPaymentStatus(orderId)).isEqualTo("PENDING");
    }

    @Test
    void processesConcurrentDuplicateDeliveryExactlyOnce() throws Exception {
        byte[] rawBody = eventJson("evt_conc_1", "payment.succeeded", orderId, "pay_conc_1", "448.25", "INR");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return postSigned(rawBody, TEST_WEBHOOK_SECRET);
                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            ResponseEntity<String> first = futures.get(0).get(30, TimeUnit.SECONDS);
            ResponseEntity<String> second = futures.get(1).get(30, TimeUnit.SECONDS);

            assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        assertThat(countRows("payment_webhook_events")).isEqualTo(1);
        assertThat(countRows("payments")).isEqualTo(1);
        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void allowsSucceededPaymentRetryAfterFailedPayment() {
        byte[] failed = eventJson("evt_retry_fail", "payment.failed", orderId, "pay_retry_fail", "448.25", "INR");
        byte[] succeeded = eventJson("evt_retry_succ", "payment.succeeded", orderId, "pay_retry_succ", "448.25", "INR");

        assertThat(postSigned(failed, TEST_WEBHOOK_SECRET).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderPaymentStatus(orderId)).isEqualTo("FAILED");
        assertThat(postSigned(succeeded, TEST_WEBHOOK_SECRET).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
        assertThat(countRows("payment_webhook_events")).isEqualTo(2);
        assertThat(countRows("payments")).isEqualTo(2);
        Integer succeededCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ? AND status = 'SUCCEEDED' AND provider_reference = 'pay_retry_succ'",
                Integer.class,
                orderId);
        assertThat(succeededCount).isEqualTo(1);
    }

    @Test
    void rejectsProviderReferenceCollisionAcrossDifferentOrders() {
        UUID secondOrderId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, "
                        + "total_amount, delivery_latitude, delivery_longitude, "
                        + "idempotency_key, request_fingerprint) "
                        + "VALUES (?, ?, ?, 'PLACED', 'PENDING', ?, 17.385, 78.4867, ?, ?)",
                secondOrderId,
                customerId,
                restaurantId,
                ORDER_TOTAL,
                "wh-order-idem-2",
                "wh-order-fp-2");

        byte[] first = eventJson("evt_ref_1", "payment.succeeded", orderId, "pay_shared_ref", "448.25", "INR");
        byte[] collision = eventJson("evt_ref_2", "payment.succeeded", secondOrderId, "pay_shared_ref", "448.25", "INR");

        assertThat(postSigned(first, TEST_WEBHOOK_SECRET).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> second = postSigned(collision, TEST_WEBHOOK_SECRET);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody()).contains("\"code\":\"PAYMENT_CONFLICT\"");
        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
        assertThat(orderPaymentStatus(secondOrderId)).isEqualTo("PENDING");
        assertThat(countRows("payments")).isEqualTo(1);
        assertThat(countRows("payment_webhook_events")).isEqualTo(1);
    }

    @Test
    void processesConcurrentDistinctSucceededEventsForSameOrderOnce() throws Exception {
        byte[] firstEvent = eventJson("evt_race_a", "payment.succeeded", orderId, "pay_race_a", "448.25", "INR");
        byte[] secondEvent = eventJson("evt_race_b", "payment.succeeded", orderId, "pay_race_b", "448.25", "INR");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<ResponseEntity<String>> futureA = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return postSigned(firstEvent, TEST_WEBHOOK_SECRET);
            });
            Future<ResponseEntity<String>> futureB = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return postSigned(secondEvent, TEST_WEBHOOK_SECRET);
            });

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<HttpStatus> statuses = List.of(
                    HttpStatus.valueOf(futureA.get(30, TimeUnit.SECONDS).getStatusCode().value()),
                    HttpStatus.valueOf(futureB.get(30, TimeUnit.SECONDS).getStatusCode().value()));
            assertThat(statuses).containsExactlyInAnyOrder(HttpStatus.OK, HttpStatus.CONFLICT);
        }

        assertThat(orderPaymentStatus(orderId)).isEqualTo("SUCCEEDED");
        assertThat(countRows("payment_webhook_events")).isEqualTo(1);
        assertThat(countRows("payments")).isEqualTo(1);
    }

    @Test
    void rollsBackWebhookEventPaymentAndOrderStateWhenWebhookEventUpdateFails() {
        createFailingTrigger(
                "payment_webhook_events",
                "UPDATE",
                "trg_fail_webhook_update_test",
                "fn_fail_webhook_update_test");
        try {
            byte[] rawBody = eventJson("evt_rb_evt", "payment.succeeded", orderId, "pay_rb_evt", "448.25", "INR");

            ResponseEntity<String> response = postSigned(rawBody, TEST_WEBHOOK_SECRET);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody()).contains("\"code\":\"INTERNAL_ERROR\"");
        } finally {
            dropFailingTrigger("payment_webhook_events", "trg_fail_webhook_update_test", "fn_fail_webhook_update_test");
        }

        assertThat(countRows("payment_webhook_events")).isZero();
        assertThat(countRows("payments")).isZero();
        assertThat(orderPaymentStatus(orderId)).isEqualTo("PENDING");
    }

    @Test
    void rejectsInvalidSignatureAndInvalidPayloadBeforeAnyPersistence() {
        byte[] validBody = eventJson("evt_guard_1", "payment.succeeded", orderId, "pay_guard_1", "448.25", "INR");
        byte[] malformedBody = "{invalid-json".getBytes(StandardCharsets.UTF_8);
        byte[] unsupportedBody = eventJson("evt_guard_2", "payment.refunded", orderId, "pay_guard_2", "448.25", "INR");

        assertThat(postSigned(validBody, "wrong-secret").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(postSigned(malformedBody, "wrong-secret").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(postSigned(malformedBody, TEST_WEBHOOK_SECRET).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(postSigned(unsupportedBody, TEST_WEBHOOK_SECRET).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(countRows("payment_webhook_events")).isZero();
        assertThat(countRows("payments")).isZero();
        assertThat(orderPaymentStatus(orderId)).isEqualTo("PENDING");
    }

    private void insertUser(UUID id, String email, String role) {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)",
                id,
                email,
                "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu",
                role);
    }

    private void createFailingTrigger(String table, String event, String triggerName, String functionName) {
        jdbcTemplate.execute("""
                CREATE FUNCTION %s()
                RETURNS trigger
                LANGUAGE plpgsql
                AS $$
                BEGIN
                    RAISE EXCEPTION 'forced persistence failure' USING ERRCODE = '23514';
                END;
                $$
                """.formatted(functionName));
        jdbcTemplate.execute("""
                CREATE TRIGGER %s
                BEFORE %s ON %s
                FOR EACH ROW
                EXECUTE FUNCTION %s()
                """.formatted(triggerName, event, table, functionName));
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

    private ResponseEntity<String> postSigned(byte[] rawBody, String secret) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(STRIPE_SIGNATURE_HEADER, signatureHeader(secret, rawBody));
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

    private String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (Exception exception) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable.", exception);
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
