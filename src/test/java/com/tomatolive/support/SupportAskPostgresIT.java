package com.tomatolive.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tomatolive.order.service.EtaCalculator;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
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
                "tomato.security.jwt-secret=" + SupportAskPostgresIT.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "tomato.support.api-key=stub-gemini-key",
                "tomato.support.model=stub-gemini-model",
                "tomato.support.timeout-seconds=5",
                "spring.flyway.enabled=true"
        })
@Import(SupportAskPostgresIT.FixedClockConfiguration.class)
class SupportAskPostgresIT {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-25T12:00:00Z");
    private static final AtomicInteger MODEL_CALLS = new AtomicInteger();
    private static final AtomicReference<String> SECOND_TURN_TOOL_STATUS = new AtomicReference<>();
    private static final AtomicReference<JsonNode> SECOND_TURN_DELAY_RESULT = new AtomicReference<>();
    private static HttpServer STUB_GEMINI;

    @TestConfiguration
    static class FixedClockConfiguration {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }
    }

    @DynamicPropertySource
    static void configureInfrastructure(DynamicPropertyRegistry registry) throws IOException {
        String url = IdentitySchemaPostgresIT.validateTestDbUrl(requireEnv("TEST_DB_URL"));
        String username = requireEnv("TEST_DB_USERNAME");
        String password = requireEnv("TEST_DB_PASSWORD");
        registry.add("tomato.database.url", () -> url);
        registry.add("tomato.database.username", () -> username);
        registry.add("tomato.database.password", () -> password);

        if (STUB_GEMINI == null) {
            ObjectMapper mapper = new ObjectMapper();
            STUB_GEMINI = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            STUB_GEMINI.createContext("/v1beta/models/stub-gemini-model:generateContent", exchange -> {
                String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int idx = MODEL_CALLS.getAndIncrement();
                String reply;
                if (idx == 0) {
                    reply = """
                            {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"getOrderInformation","args":{}}},{"functionCall":{"name":"getRiderAssignmentAndLocation","args":{}}},{"functionCall":{"name":"getDispatchInformation","args":{}}},{"functionCall":{"name":"getDelayClassificationFacts","args":{}}}]}}]}
                            """;
                } else {
                    JsonNode root = mapper.readTree(reqBody);
                    JsonNode toolParts = root.path("contents").get(2).path("parts");
                    SECOND_TURN_TOOL_STATUS.set(
                            toolParts.get(0).path("functionResponse").path("response").path("result").path("status").asText());
                    SECOND_TURN_DELAY_RESULT.set(
                            toolParts.get(3).path("functionResponse").path("response").path("result"));
                    reply = """
                            {"candidates":[{"content":{"role":"model","parts":[{"text":"Your order is READY and waiting for a rider after dispatch retries. ETA is unavailable."}]}}]}
                            """;
                }
                sendJson(exchange, 200, reply);
            });
            STUB_GEMINI.start();
        }
        String baseUrl = "http://127.0.0.1:" + STUB_GEMINI.getAddress().getPort();
        registry.add("tomato.support.base-url", () -> baseUrl);
    }

    @AfterAll
    static void stopStub() {
        if (STUB_GEMINI != null) {
            STUB_GEMINI.stop(0);
            STUB_GEMINI = null;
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

    private UUID customerOneUserId;
    private UUID customerOneId;
    private UUID customerTwoUserId;
    private UUID restaurantId;
    private UUID riderId;

    @BeforeEach
    void seed() {
        cleanTables();
        MODEL_CALLS.set(0);
        SECOND_TURN_TOOL_STATUS.set(null);
        SECOND_TURN_DELAY_RESULT.set(null);

        customerOneUserId = UUID.randomUUID();
        customerTwoUserId = UUID.randomUUID();
        UUID restUserId = UUID.randomUUID();
        UUID riderUserId = UUID.randomUUID();
        customerOneId = UUID.randomUUID();
        UUID customerTwoId = UUID.randomUUID();
        restaurantId = UUID.randomUUID();
        riderId = UUID.randomUUID();

        insertUser(customerOneUserId, "ask-c1@example.com", "CUSTOMER");
        insertUser(customerTwoUserId, "ask-c2@example.com", "CUSTOMER");
        insertUser(restUserId, "ask-rest@example.com", "RESTAURANT");
        insertUser(riderUserId, "ask-rider@example.com", "RIDER");

        jdbcTemplate.update("INSERT INTO customers (id, user_id, name) VALUES (?, ?, 'Customer One')", customerOneId, customerOneUserId);
        jdbcTemplate.update("INSERT INTO customers (id, user_id, name) VALUES (?, ?, 'Customer Two')", customerTwoId, customerTwoUserId);
        jdbcTemplate.update("INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, 'Ask Bistro', 17.40, 78.50)", restaurantId, restUserId);
        jdbcTemplate.update("INSERT INTO riders (id, user_id, name, capacity, available) VALUES (?, ?, 'Ask Rider', 2, TRUE)", riderId, riderUserId);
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
    void answersOwnedOrderUsingRealDatabaseFactsAndToolCallsAndBlocksCrossCustomerAccess() throws Exception {
        UUID orderId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total_amount, "
                        + "delivery_latitude, delivery_longitude, idempotency_key, request_fingerprint, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'READY', 'SUCCEEDED', 300.00, 17.42, 78.52, ?, ?, ?, ?)",
                orderId, customerOneId, restaurantId, "ask-idem-1", "fp-ask-1", utc(FIXED_NOW.minusSeconds(300)), utc(FIXED_NOW.minusSeconds(180)));
        jdbcTemplate.update(
                "INSERT INTO order_status_history (id, order_id, from_status, to_status, changed_by_user_id, occurred_at) "
                        + "VALUES (?, ?, 'ACCEPTED', 'READY', ?, ?)",
                UUID.randomUUID(), orderId, customerOneUserId, utc(FIXED_NOW.minusSeconds(180)));
        jdbcTemplate.update(
                "INSERT INTO dispatch_offers (id, order_id, rider_id, status, distance_meters, created_at, expires_at, responded_at) "
                        + "VALUES (?, ?, ?, 'EXPIRED', 250.00, ?, ?, ?)",
                UUID.randomUUID(), orderId, riderId, utc(FIXED_NOW.minusSeconds(150)), utc(FIXED_NOW.minusSeconds(120)), utc(FIXED_NOW.minusSeconds(120)));

        ResponseEntity<String> crossCustomer = postAsk(
                "{\"orderId\":\"" + orderId + "\",\"customerId\":\"" + customerOneId + "\",\"question\":\"Where is my order?\"}",
                signJwt(customerTwoUserId, "CUSTOMER"));
        assertThat(crossCustomer.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(MODEL_CALLS.get()).isZero();

        ResponseEntity<String> missingOrder = postAsk(
                "{\"orderId\":\"" + UUID.randomUUID() + "\",\"question\":\"Where is my order?\"}",
                signJwt(customerOneUserId, "CUSTOMER"));
        assertThat(missingOrder.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(MODEL_CALLS.get()).isZero();

        ResponseEntity<String> ok = postAsk(
                "{\"orderId\":\"" + orderId + "\",\"question\":\"Why is my order late?\"}",
                signJwt(customerOneUserId, "CUSTOMER"));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode json = objectMapper.readTree(ok.getBody());
        assertThat(json.get("orderId").asText()).isEqualTo(orderId.toString());
        assertThat(json.get("delayReason").asText()).isEqualTo("DISPATCH_RETRIES");
        assertThat(json.get("etaAvailable").asBoolean()).isFalse();
        assertThat(json.get("etaMinutes").isNull()).isTrue();
        assertThat(json.get("answer").asText()).contains("READY").contains("ETA is unavailable");
        assertThat(json.get("evidence").toString()).contains("1 expired");
        assertThat(MODEL_CALLS.get()).isEqualTo(2);
        assertThat(SECOND_TURN_TOOL_STATUS.get()).isEqualTo("READY");
        assertThat(SECOND_TURN_DELAY_RESULT.get().path("etaAvailable").asBoolean()).isFalse();
        assertThat(SECOND_TURN_DELAY_RESULT.get().path("etaMinutes").isNull()).isTrue();
    }

    @Test
    void reportsIdenticalDeterministicEtaAcrossTrackingSseAndSupportAskForFreshAndStaleLocations() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total_amount, "
                        + "delivery_latitude, delivery_longitude, idempotency_key, request_fingerprint, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'PICKED_UP', 'SUCCEEDED', 300.00, 17.42, 78.52, ?, ?, ?, ?)",
                orderId, customerOneId, restaurantId, "ask-idem-eta", "fp-ask-eta",
                utc(FIXED_NOW.minusSeconds(300)), utc(FIXED_NOW.minusSeconds(120)));
        jdbcTemplate.update(
                "INSERT INTO order_status_history (id, order_id, from_status, to_status, changed_by_user_id, occurred_at) "
                        + "VALUES (?, ?, 'READY', 'PICKED_UP', ?, ?)",
                UUID.randomUUID(), orderId, customerOneUserId, utc(FIXED_NOW.minusSeconds(120)));
        jdbcTemplate.update(
                "INSERT INTO dispatch_offers (id, order_id, rider_id, status, distance_meters, created_at, expires_at, responded_at) "
                        + "VALUES (?, ?, ?, 'ACCEPTED', 250.00, ?, ?, ?)",
                offerId, orderId, riderId, utc(FIXED_NOW.minusSeconds(210)), utc(FIXED_NOW.minusSeconds(180)), utc(FIXED_NOW.minusSeconds(180)));
        jdbcTemplate.update(
                "INSERT INTO rider_assignments (id, order_id, rider_id, offer_id, status, assigned_at) "
                        + "VALUES (?, ?, ?, ?, 'ACTIVE', ?)",
                UUID.randomUUID(), orderId, riderId, offerId, utc(FIXED_NOW.minusSeconds(180)));
        jdbcTemplate.update(
                "UPDATE riders SET last_latitude = 17.402, last_longitude = 78.504, location_updated_at = ? WHERE id = ?",
                utc(FIXED_NOW.minusSeconds(10)), riderId);

        String token = signJwt(customerOneUserId, "CUSTOMER");
        int expectedEta = new EtaCalculator()
                .calculate("PICKED_UP", riderId, 17.402, 78.504, FIXED_NOW.minusSeconds(10),
                        17.40, 78.50, 17.42, 78.52, FIXED_NOW)
                .etaMinutes();

        JsonNode freshSse = readInitialSseEvent(orderId, token);
        ResponseEntity<String> freshAsk = postAsk(
                "{\"orderId\":\"" + orderId + "\",\"question\":\"Where is my order?\"}", token);
        assertThat(freshAsk.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode freshAskJson = objectMapper.readTree(freshAsk.getBody());

        assertThat(freshSse.get("eta_available").asBoolean()).isTrue();
        assertThat(freshSse.get("eta_minutes").asInt()).isEqualTo(expectedEta).isPositive();
        assertThat(freshAskJson.get("etaAvailable").asBoolean()).isTrue();
        assertThat(freshAskJson.get("etaMinutes").asInt()).isEqualTo(expectedEta);
        assertThat(SECOND_TURN_DELAY_RESULT.get().path("etaAvailable").asBoolean()).isTrue();
        assertThat(SECOND_TURN_DELAY_RESULT.get().path("etaMinutes").asInt()).isEqualTo(expectedEta);

        MODEL_CALLS.set(0);
        SECOND_TURN_DELAY_RESULT.set(null);
        jdbcTemplate.update(
                "UPDATE riders SET last_latitude = 17.402, last_longitude = 78.504, location_updated_at = ? WHERE id = ?",
                utc(FIXED_NOW.minusSeconds(61)), riderId);

        JsonNode staleSse = readInitialSseEvent(orderId, token);
        ResponseEntity<String> staleAsk = postAsk(
                "{\"orderId\":\"" + orderId + "\",\"question\":\"Where is my order?\"}", token);
        assertThat(staleAsk.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode staleAskJson = objectMapper.readTree(staleAsk.getBody());

        assertThat(staleSse.get("eta_available").asBoolean()).isFalse();
        assertThat(staleSse.get("eta_minutes").isNull()).isTrue();
        assertThat(staleAskJson.get("etaAvailable").asBoolean()).isFalse();
        assertThat(staleAskJson.get("etaMinutes").isNull()).isTrue();
        assertThat(SECOND_TURN_DELAY_RESULT.get().path("etaAvailable").asBoolean()).isFalse();
        assertThat(SECOND_TURN_DELAY_RESULT.get().path("etaMinutes").isNull()).isTrue();
    }

    private JsonNode readInitialSseEvent(UUID orderId, String token) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(
                "http://127.0.0.1:" + port + "/api/orders/" + orderId + "/track").toURL().openConnection();
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Accept", MediaType.TEXT_EVENT_STREAM_VALUE);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
            assertThat(connection.getResponseCode()).isEqualTo(200);
            StringBuilder data = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() && !data.isEmpty()) {
                    return objectMapper.readTree(data.toString());
                }
                if (line.startsWith("data:")) {
                    data.append(line.substring("data:".length()).trim());
                }
            }
            throw new IOException("SSE stream ended before initial event arrived.");
        } finally {
            connection.disconnect();
        }
    }

    private ResponseEntity<String> postAsk(String body, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        return restTemplate.exchange(
                "/api/support/ask", HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private void insertUser(UUID id, String email, String role) {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)",
                id, email, "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu", role);
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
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
