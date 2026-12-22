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
import java.util.ArrayList;
import java.util.Date;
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
                "tomato.security.jwt-secret=" + OrderCreationPostgresIT.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "spring.flyway.enabled=true"
        })
@Import(OrderCreationPostgresIT.FixedClockConfiguration.class)
class OrderCreationPostgresIT {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-22T12:00:00Z");
    private static final String ORDERS_PATH = "/api/orders";
    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    private static final UUID RESTAURANT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID PIZZA_ITEM_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID DRINK_ITEM_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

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

    private UUID customerOneUserId;
    private UUID customerOneId;
    private UUID customerTwoUserId;
    private UUID customerTwoId;

    @BeforeEach
    void seedIdentityRows() {
        cleanOrderTables();
        UUID restaurantUserId = UUID.randomUUID();
        customerOneUserId = UUID.randomUUID();
        customerOneId = UUID.randomUUID();
        customerTwoUserId = UUID.randomUUID();
        customerTwoId = UUID.randomUUID();

        insertUser(restaurantUserId, "restaurant@example.com", "RESTAURANT");
        insertUser(customerOneUserId, "customer1@example.com", "CUSTOMER");
        insertUser(customerTwoUserId, "customer2@example.com", "CUSTOMER");

        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, ?, ?)",
                RESTAURANT_ID,
                restaurantUserId,
                "Test Bistro",
                17.40,
                78.50);
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                customerOneId,
                customerOneUserId,
                "Customer One");
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                customerTwoId,
                customerTwoUserId,
                "Customer Two");
    }

    @AfterEach
    void cleanOrderTables() {
        jdbcTemplate.execute("DELETE FROM outbox_events");
        jdbcTemplate.execute("DELETE FROM order_status_history");
        jdbcTemplate.execute("DELETE FROM order_items");
        jdbcTemplate.execute("DELETE FROM orders");
        jdbcTemplate.execute("DELETE FROM customers");
        jdbcTemplate.execute("DELETE FROM restaurants");
        jdbcTemplate.execute("DELETE FROM users");
    }

    @Test
    void persistsOrderItemsAndInitialStatusHistoryAtomicallyWithoutOutboxEvents() throws Exception {
        String token = signJwt(customerOneUserId, "CUSTOMER");
        ResponseEntity<String> response = postOrder(token, "pg-create-1", validOrderPayload());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID orderId = UUID.fromString(objectMapper.readTree(response.getBody()).get("orderId").asText());

        Map<String, Object> orderRow = jdbcTemplate.queryForMap(
                "SELECT id, customer_id, restaurant_id, status, payment_status, total_amount, "
                        + "delivery_latitude, delivery_longitude, idempotency_key, request_fingerprint, "
                        + "response_snapshot::text AS snapshot FROM orders WHERE id = ?",
                orderId);
        assertThat(orderRow.get("customer_id")).isEqualTo(customerOneId);
        assertThat(orderRow.get("restaurant_id")).isEqualTo(RESTAURANT_ID);
        assertThat(orderRow.get("status")).isEqualTo("PLACED");
        assertThat(orderRow.get("payment_status")).isEqualTo("PENDING");
        assertThat((BigDecimal) orderRow.get("total_amount")).isEqualByComparingTo("448.25");
        assertThat(orderRow.get("idempotency_key")).isEqualTo("pg-create-1");
        assertThat((String) orderRow.get("request_fingerprint")).isNotBlank();
        assertThat((String) orderRow.get("snapshot")).isNotBlank();

        assertThat(countRows("order_items")).isEqualTo(2);
        Map<String, Object> historyRow = jdbcTemplate.queryForMap(
                "SELECT from_status, to_status, changed_by_user_id FROM order_status_history WHERE order_id = ?",
                orderId);
        assertThat(historyRow.get("from_status")).isNull();
        assertThat(historyRow.get("to_status")).isEqualTo("PLACED");
        assertThat(historyRow.get("changed_by_user_id")).isEqualTo(customerOneUserId);
        assertThat(countRows("outbox_events")).isZero();
    }

    @Test
    void replaysPersistedSnapshotAndEnforcesPerCustomerIdempotency() throws Exception {
        String customerOneToken = signJwt(customerOneUserId, "CUSTOMER");
        String customerTwoToken = signJwt(customerTwoUserId, "CUSTOMER");
        String sharedKey = "pg-idem-key";

        ResponseEntity<String> first = postOrder(customerOneToken, sharedKey, validOrderPayload());
        ResponseEntity<String> replay = postOrder(customerOneToken, sharedKey, validOrderPayload());
        ResponseEntity<String> conflict = postOrder(customerOneToken, sharedKey, conflictingOrderPayload());
        ResponseEntity<String> otherCustomer = postOrder(customerTwoToken, sharedKey, validOrderPayload());

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(objectMapper.readTree(replay.getBody()))
                .isEqualTo(objectMapper.readTree(first.getBody()));
        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.getBody()).contains("\"code\":\"IDEMPOTENCY_KEY_CONFLICT\"");
        assertThat(otherCustomer.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        JsonNode firstJson = objectMapper.readTree(first.getBody());
        JsonNode otherJson = objectMapper.readTree(otherCustomer.getBody());
        assertThat(otherJson.get("orderId").asText()).isNotEqualTo(firstJson.get("orderId").asText());
        assertThat(otherJson.get("customerId").asText()).isEqualTo(customerTwoId.toString());

        assertThat(countRows("orders")).isEqualTo(2);
        assertThat(countRows("order_items")).isEqualTo(4);
        assertThat(countRows("order_status_history")).isEqualTo(2);
        assertThat(countRows("outbox_events")).isZero();
    }

    @Test
    void rollsBackEntireOrderWhenItemPersistenceFails() {
        createFailingTrigger("order_items", "trg_fail_order_items_test", "fn_fail_order_items_test");
        try {
            ResponseEntity<String> response = postOrder(
                    signJwt(customerOneUserId, "CUSTOMER"),
                    "rollback-items",
                    validOrderPayload());
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody()).contains("\"code\":\"INTERNAL_ERROR\"");
        } finally {
            dropFailingTrigger("order_items", "trg_fail_order_items_test", "fn_fail_order_items_test");
        }

        assertThat(countRows("orders")).isZero();
        assertThat(countRows("order_items")).isZero();
        assertThat(countRows("order_status_history")).isZero();
        assertThat(countRows("outbox_events")).isZero();
    }

    @Test
    void rollsBackEntireOrderWhenStatusHistoryPersistenceFails() {
        createFailingTrigger("order_status_history", "trg_fail_order_history_test", "fn_fail_order_history_test");
        try {
            ResponseEntity<String> response = postOrder(
                    signJwt(customerOneUserId, "CUSTOMER"),
                    "rollback-history",
                    validOrderPayload());
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody()).contains("\"code\":\"INTERNAL_ERROR\"");
        } finally {
            dropFailingTrigger("order_status_history", "trg_fail_order_history_test", "fn_fail_order_history_test");
        }

        assertThat(countRows("orders")).isZero();
        assertThat(countRows("order_items")).isZero();
        assertThat(countRows("order_status_history")).isZero();
        assertThat(countRows("outbox_events")).isZero();
    }

    @Test
    void createsExactlyOneOrderForConcurrentIdenticalRequests() throws Exception {
        String token = signJwt(customerOneUserId, "CUSTOMER");
        String sharedKey = "pg-concurrent-key";
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return postOrder(token, sharedKey, validOrderPayload());
                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            ResponseEntity<String> first = futures.get(0).get(30, TimeUnit.SECONDS);
            ResponseEntity<String> second = futures.get(1).get(30, TimeUnit.SECONDS);

            assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(objectMapper.readTree(second.getBody()))
                    .isEqualTo(objectMapper.readTree(first.getBody()));
        }

        assertThat(countRows("orders")).isEqualTo(1);
        assertThat(countRows("order_items")).isEqualTo(2);
        assertThat(countRows("order_status_history")).isEqualTo(1);
        assertThat(countRows("outbox_events")).isZero();
    }

    private void insertUser(UUID id, String email, String role) {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)",
                id,
                email,
                "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu",
                role);
    }

    private void createFailingTrigger(String table, String triggerName, String functionName) {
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
                BEFORE INSERT ON %s
                FOR EACH ROW
                EXECUTE FUNCTION %s()
                """.formatted(triggerName, table, functionName));
    }

    private void dropFailingTrigger(String table, String triggerName, String functionName) {
        jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + triggerName + " ON " + table);
        jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + functionName + "()");
    }

    private int countRows(String table) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        assertThat(count).isNotNull();
        return count;
    }

    private String validOrderPayload() {
        return """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": [
                    { "menuItemId": "%s", "quantity": 2 },
                    { "menuItemId": "%s", "quantity": 1 }
                  ]
                }
                """.formatted(RESTAURANT_ID, PIZZA_ITEM_ID, DRINK_ITEM_ID);
    }

    private String conflictingOrderPayload() {
        return """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": [
                    { "menuItemId": "%s", "quantity": 3 }
                  ]
                }
                """.formatted(RESTAURANT_ID, PIZZA_ITEM_ID);
    }

    private ResponseEntity<String> postOrder(String token, String idempotencyKey, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        headers.set(IDEMPOTENCY_KEY_HEADER, idempotencyKey);
        return restTemplate.exchange(
                ORDERS_PATH,
                HttpMethod.POST,
                new HttpEntity<>(jsonBody, headers),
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

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return value;
    }
}
