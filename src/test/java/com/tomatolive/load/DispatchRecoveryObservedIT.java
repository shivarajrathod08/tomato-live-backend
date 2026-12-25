package com.tomatolive.load;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.dispatch.repository.DispatchRepository;
import com.tomatolive.dispatch.service.DispatchService;
import com.tomatolive.shared.config.RedisConnectivityIT;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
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
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@Tag("postgres")
@Tag("redis")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+")
@EnabledIfEnvironmentVariable(named = "TEST_REDIS_HOST", matches = ".+")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=test-only-observed-recovery-jwt-secret-32-bytes",
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=" + DispatchRecoveryObservedIT.TEST_WEBHOOK_SECRET,
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.eval.actors-enabled=true",
                "tomato.workers.enabled=true",
                "tomato.workers.outbox-poll-interval=100ms",
                "tomato.workers.stream-poll-interval=100ms",
                "tomato.workers.recovery-poll-interval=150ms",
                "tomato.workers.expiry-poll-interval=5s",
                "tomato.dispatch.max-radius-meters=10000",
                "spring.flyway.enabled=true"
        })
class DispatchRecoveryObservedIT {

    static final String TEST_WEBHOOK_SECRET = "test-only-observed-recovery-webhook-secret";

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
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    private DispatchService dispatchService;

    @MockitoSpyBean
    private DispatchRepository dispatchRepository;

    private DispatchRecoveryObserver observer;

    @BeforeEach
    void setUp() {
        cleanTables();
        observer = new DispatchRecoveryObserver();
        observer.attach(dispatchService, dispatchRepository);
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
        jdbcTemplate.execute("DELETE FROM menu_items");
        jdbcTemplate.execute("DELETE FROM riders");
        jdbcTemplate.execute("DELETE FROM customers");
        jdbcTemplate.execute("DELETE FROM restaurants");
        jdbcTemplate.execute("DELETE FROM users");
    }

    @Test
    void observesRealRecoveryOfferSeparatelyFromInitialDispatchOffer() throws Exception {
        String bootstrapBody = """
                {"riders":1,"restaurants":1,"customers":1,"near":{"lat":17.385,"lng":78.4867},"rider_capacity":2}
                """;
        ResponseEntity<String> bootstrapResp = exchangeJson(
                HttpMethod.POST, "/api/eval/actors", bootstrapBody, null, null);
        assertThat(bootstrapResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode actors = objectMapper.readTree(bootstrapResp.getBody());
        UUID riderId = UUID.fromString(actors.get("riders").get(0).get("id").asText());
        String riderToken = actors.get("riders").get(0).get("token").asText();
        UUID restaurantId = UUID.fromString(actors.get("restaurants").get(0).get("id").asText());
        String restaurantToken = actors.get("restaurants").get(0).get("token").asText();
        String customerToken = actors.get("customers").get(0).get("token").asText();
        UUID menuItemId = jdbcTemplate.queryForObject(
                "SELECT id FROM menu_items WHERE restaurant_id = ? AND available = TRUE ORDER BY id LIMIT 1",
                UUID.class, restaurantId);

        assertThat(exchangeJson(
                HttpMethod.PUT, "/api/riders/me/availability", "{\"available\":false}", riderToken, null)
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        UUID strandedOrderId = createPayAndMarkReady(restaurantId, menuItemId, customerToken, restaurantToken);
        assertThat(observer.awaitCycles(2, Duration.ofSeconds(10))).isTrue();
        assertThat(pendingOfferCount(strandedOrderId)).isZero();

        assertThat(exchangeJson(
                HttpMethod.PUT, "/api/riders/me/availability", "{\"available\":true}", riderToken, null)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchangeJson(
                HttpMethod.POST, "/api/riders/" + riderId + "/location",
                "{\"lat\":17.385,\"lng\":78.4867}", riderToken, null).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(observer.awaitRecoveredOrder(strandedOrderId, Duration.ofSeconds(10))).isTrue();
        DispatchRecoveryObserver.RecoveryMetrics metrics = observer.snapshot();
        assertThat(metrics.recoveryCyclesObserved()).isGreaterThanOrEqualTo(2);
        assertThat(metrics.recoveryCandidatesExamined()).isGreaterThanOrEqualTo(1);
        assertThat(metrics.actualRecoveryOffersCreated()).isEqualTo(1);
        assertThat(metrics.recoveredOrderIds()).containsExactly(strandedOrderId);
        assertThat(metrics.recoveryFailures()).isZero();
        assertThat(pendingOfferCount(strandedOrderId)).isEqualTo(1);

        UUID normalOrderId = createPayAndMarkReady(restaurantId, menuItemId, customerToken, restaurantToken);
        long deadlineNanos = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (pendingOfferCount(normalOrderId) == 0 && System.nanoTime() < deadlineNanos) {
            observer.awaitCycles(observer.snapshot().recoveryCyclesObserved() + 1, Duration.ofMillis(200));
        }
        assertThat(pendingOfferCount(normalOrderId)).isEqualTo(1);

        DispatchLoadInvariantVerifier.InvariantResult invariants = DispatchLoadInvariantVerifier.verify(jdbcTemplate);
        assertThat(invariants.passed()).isTrue();
        assertThat(invariants.duplicateActiveAssignments()).isZero();
        assertThat(invariants.riderCapacityViolations()).isZero();
    }

    private UUID createPayAndMarkReady(
            UUID restaurantId,
            UUID menuItemId,
            String customerToken,
            String restaurantToken) throws Exception {
        String orderBody = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.40,
                  "deliveryLongitude": 78.50,
                  "items": [{"menuItemId": "%s", "quantity": 1}]
                }
                """.formatted(restaurantId, menuItemId);
        ResponseEntity<String> orderResp = exchangeJson(
                HttpMethod.POST, "/api/orders", orderBody, customerToken, "obs-" + UUID.randomUUID());
        assertThat(orderResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode orderJson = objectMapper.readTree(orderResp.getBody());
        UUID orderId = UUID.fromString(orderJson.get("id").asText());
        BigDecimal totalAmount = new BigDecimal(orderJson.get("total").asText());

        byte[] webhookBody = ("""
                {"id":"evt_obs_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":%s}}
                """.formatted(orderId, orderId, totalAmount.toPlainString())).getBytes(StandardCharsets.UTF_8);
        HttpHeaders webhookHeaders = new HttpHeaders();
        webhookHeaders.setContentType(MediaType.APPLICATION_JSON);
        webhookHeaders.set("X-Signature", signWebhook(webhookBody));
        assertThat(restTemplate.exchange(
                "/api/payments/webhook", HttpMethod.POST, new HttpEntity<>(webhookBody, webhookHeaders), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchangeJson(
                HttpMethod.POST, "/api/orders/" + orderId + "/status", "{\"status\":\"ACCEPTED\"}", restaurantToken, null)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchangeJson(
                HttpMethod.POST, "/api/orders/" + orderId + "/status", "{\"status\":\"READY\"}", restaurantToken, null)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        return orderId;
    }

    private ResponseEntity<String> exchangeJson(
            HttpMethod method, String path, String body, String token, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        HttpEntity<String> entity = body == null ? new HttpEntity<>(headers) : new HttpEntity<>(body, headers);
        return restTemplate.exchange(path, method, entity, String.class);
    }

    private int pendingOfferCount(UUID orderId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'",
                Integer.class, orderId);
        return count == null ? 0 : count;
    }

    private String signWebhook(byte[] rawBody) {
        long timestamp = Instant.now().getEpochSecond();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(TEST_WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to sign test webhook.", exception);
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
