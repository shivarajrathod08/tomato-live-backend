package com.tomatolive.deployment;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.dispatch.service.DispatchService;
import com.tomatolive.shared.config.RedisConnectivityIT;
import com.tomatolive.shared.messaging.DispatchStreamConsumer;
import com.tomatolive.shared.messaging.OutboxDispatchPublisher;
import com.tomatolive.shared.messaging.RedisStreamConstants;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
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
@Tag("redis")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+")
@EnabledIfEnvironmentVariable(named = "TEST_REDIS_HOST", matches = ".+")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=test-only-jwt-secret-value-at-least-32-bytes",
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=" + EvaluatorJourneyPostgresIT.TEST_WEBHOOK_SECRET,
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.eval.actors-enabled=true",
                "tomato.dispatch.max-radius-meters=10000",
                "spring.flyway.enabled=true"
        })
class EvaluatorJourneyPostgresIT {

    static final String TEST_WEBHOOK_SECRET = "test-only-evaluator-journey-webhook-secret";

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

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private OutboxDispatchPublisher outboxDispatchPublisher;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private com.tomatolive.shared.messaging.RedisStreamClient redisStreamClient;

    @BeforeEach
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
    void executesCompleteEvaluatorJourneyFromBootstrapToDeliveryWithSse() throws Exception {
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

        List<UUID> menuItemIds = jdbcTemplate.queryForList(
                "SELECT id FROM menu_items WHERE restaurant_id = ? AND available = TRUE",
                UUID.class,
                restaurantId);
        assertThat(menuItemIds)
                .as("Bootstrapped restaurant has no available menu_items for POST /api/orders")
                .isNotEmpty();

        UUID menuItemId = menuItemIds.getFirst();
        String createOrderBody = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.40,
                  "deliveryLongitude": 78.50,
                  "items": [{"menuItemId": "%s", "quantity": 1}]
                }
                """.formatted(restaurantId, menuItemId);
        ResponseEntity<String> orderResp = exchangeJson(
                HttpMethod.POST, "/api/orders", createOrderBody, customerToken, "eval-journey-" + UUID.randomUUID());
        assertThat(orderResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode orderJson = objectMapper.readTree(orderResp.getBody());
        UUID orderId = UUID.fromString(orderJson.get("id").asText());
        BigDecimal totalAmount = new BigDecimal(orderJson.get("total").asText());

        byte[] webhookBody = ("""
                {"id":"evt_journey_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":%s}}
                """.formatted(orderId, orderId, totalAmount.toPlainString())).getBytes(StandardCharsets.UTF_8);
        HttpHeaders webhookHeaders = new HttpHeaders();
        webhookHeaders.setContentType(MediaType.APPLICATION_JSON);
        webhookHeaders.set("X-Signature", signWebhook(webhookBody));
        ResponseEntity<String> webhookResp = restTemplate.exchange(
                "/api/payments/webhook", HttpMethod.POST, new HttpEntity<>(webhookBody, webhookHeaders), String.class);
        assertThat(webhookResp.getStatusCode()).isEqualTo(HttpStatus.OK);

        try (SseSubscription sub = openStream(orderId, customerToken)) {
            assertThat(objectMapper.readTree(sub.nextEventData()).get("status").asText()).isEqualTo("PLACED");

            CompletableFuture<String> acceptedEvent = sub.nextEventDataAsync();
            ResponseEntity<String> acceptOrderResp = exchangeJson(
                    HttpMethod.POST, "/api/orders/" + orderId + "/status", "{\"status\":\"ACCEPTED\"}",
                    restaurantToken, null);
            assertThat(acceptOrderResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(objectMapper.readTree(acceptedEvent.get(10, TimeUnit.SECONDS)).get("status").asText())
                    .isEqualTo("ACCEPTED");

            CompletableFuture<String> readyEvent = sub.nextEventDataAsync();
            ResponseEntity<String> readyResp = exchangeJson(
                    HttpMethod.POST, "/api/orders/" + orderId + "/status", "{\"status\":\"READY\"}",
                    restaurantToken, null);
            assertThat(readyResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(objectMapper.readTree(readyEvent.get(10, TimeUnit.SECONDS)).get("status").asText())
                    .isEqualTo("READY");

            int published = outboxDispatchPublisher.publishNextBatch(
                    "journey-worker", 10, Duration.ofSeconds(30), Duration.ofSeconds(5));
            assertThat(published).isGreaterThanOrEqualTo(1);

            DispatchStreamConsumer consumer = new DispatchStreamConsumer(redisStreamClient);
            String group = "journey-group-" + UUID.randomUUID();
            consumer.consumeBatch(
                    RedisStreamConstants.DISPATCH_STREAM_KEY,
                    group,
                    "journey-consumer",
                    20,
                    Duration.ZERO,
                    Duration.ofSeconds(60),
                    dispatchService::handleStreamEvent);

            ResponseEntity<String> offersResp = exchangeJson(
                    HttpMethod.GET, "/api/riders/" + riderId + "/offers", null, riderToken, null);
            assertThat(offersResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode offers = objectMapper.readTree(offersResp.getBody()).get("offers");
            assertThat(offers).hasSize(1);
            UUID offerId = UUID.fromString(offers.get(0).get("offer_id").asText());

            CompletableFuture<String> assignedEvent = sub.nextEventDataAsync();
            ResponseEntity<String> acceptResp = exchangeJson(
                    HttpMethod.POST, "/api/riders/" + riderId + "/offers/" + offerId + "/accept",
                    null, riderToken, null);
            assertThat(acceptResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode assignedData = objectMapper.readTree(assignedEvent.get(10, TimeUnit.SECONDS));
            assertThat(assignedData.get("status").asText()).isEqualTo("READY");
            assertThat(assignedData.get("rider_id").asText()).isEqualTo(riderId.toString());
            assertThat(assignedData.get("rider_lat").asDouble()).isEqualTo(17.385);
            assertThat(assignedData.get("rider_lng").asDouble()).isEqualTo(78.4867);

            CompletableFuture<String> locEvent = sub.nextEventDataAsync();
            ResponseEntity<String> locResp = exchangeJson(
                    HttpMethod.POST, "/api/riders/" + riderId + "/location",
                    "{\"lat\":17.392,\"lng\":78.492}", riderToken, null);
            assertThat(locResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode locData = objectMapper.readTree(locEvent.get(10, TimeUnit.SECONDS));
            assertThat(locData.get("rider_lat").asDouble()).isEqualTo(17.392);
            assertThat(locData.get("rider_lng").asDouble()).isEqualTo(78.492);

            assertThat(exchangeJson(
                    HttpMethod.POST, "/api/orders/" + orderId + "/status", "{\"status\":\"PICKED_UP\"}",
                    riderToken, null).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(exchangeJson(
                    HttpMethod.POST, "/api/orders/" + orderId + "/status", "{\"status\":\"DELIVERED\"}",
                    riderToken, null).getStatusCode()).isEqualTo(HttpStatus.OK);

            ResponseEntity<String> finalOrder = exchangeJson(
                    HttpMethod.GET, "/api/orders/" + orderId, null, customerToken, null);
            assertThat(finalOrder.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(objectMapper.readTree(finalOrder.getBody()).get("status").asText()).isEqualTo("DELIVERED");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT active_assignments FROM riders WHERE id = ?", Integer.class, riderId)).isZero();
        }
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

    private SseSubscription openStream(UUID orderId, String token) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(
                "http://127.0.0.1:" + port + "/api/orders/" + orderId + "/track").toURL().openConnection();
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Accept", MediaType.TEXT_EVENT_STREAM_VALUE);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        assertThat(connection.getResponseCode()).isEqualTo(200);
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
        return new SseSubscription(connection, reader);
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

    private static final class SseSubscription implements Closeable {

        private final HttpURLConnection connection;
        private final BufferedReader reader;

        private SseSubscription(HttpURLConnection connection, BufferedReader reader) {
            this.connection = connection;
            this.reader = reader;
        }

        private CompletableFuture<String> nextEventDataAsync() {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return nextEventData();
                } catch (IOException exception) {
                    throw new IllegalStateException(exception);
                }
            });
        }

        private String nextEventData() throws IOException {
            StringBuilder data = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    if (!data.isEmpty()) {
                        return data.toString();
                    }
                    continue;
                }
                if (line.startsWith("data:")) {
                    if (!data.isEmpty()) {
                        data.append('\n');
                    }
                    data.append(line.substring("data:".length()).trim());
                }
            }
            throw new IOException("SSE stream ended before event arrived.");
        }

        @Override
        public void close() throws IOException {
            reader.close();
            connection.disconnect();
        }
    }
}
