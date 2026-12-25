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
import com.tomatolive.order.service.EtaCalculator;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
                "tomato.security.jwt-secret=" + OrderTrackingSsePostgresIT.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "spring.flyway.enabled=true"
        })
@Import(OrderTrackingSsePostgresIT.FixedClockConfiguration.class)
class OrderTrackingSsePostgresIT {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T18:30:00Z");
    private static final String TRACKING_EVENT_NAME = "order-tracking";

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

    @LocalServerPort
    private int port;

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

        insertUser(restaurantUserId, "track-rest@example.com", "RESTAURANT");
        insertUser(otherRestaurantUserId, "track-other-rest@example.com", "RESTAURANT");
        insertUser(customerUserId, "track-cust@example.com", "CUSTOMER");
        insertUser(otherCustomerUserId, "track-other-cust@example.com", "CUSTOMER");
        insertUser(riderUserId, "track-rider@example.com", "RIDER");
        insertUser(otherRiderUserId, "track-other-rider@example.com", "RIDER");
        insertUser(adminUserId, "track-admin@example.com", "ADMIN");

        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, 17.40, 78.50)",
                restaurantId, restaurantUserId, "Track Bistro");
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, 17.41, 78.51)",
                otherRestaurantId, otherRestaurantUserId, "Other Bistro");
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                customerId, customerUserId, "Track Customer");
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                otherCustomerId, otherCustomerUserId, "Other Customer");
        jdbcTemplate.update(
                "INSERT INTO riders (id, user_id, name, capacity, active_assignments, reserved_offers, available) "
                        + "VALUES (?, ?, ?, 2, 0, 0, TRUE)",
                riderId, riderUserId, "Track Rider");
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
    void enforcesAuthorizationAndNotFoundPoliciesForOrderTrackingStream() throws Exception {
        UUID orderId = insertOrder("READY", "SUCCEEDED");
        assignActiveRider(orderId, riderId);

        for (String token : List.of(
                signJwt(customerUserId, "CUSTOMER"),
                signJwt(restaurantUserId, "RESTAURANT"),
                signJwt(riderUserId, "RIDER"),
                signJwt(adminUserId, "ADMIN"))) {
            try (SseSubscription sub = openStream(orderId, token)) {
                assertThat(sub.statusCode).isEqualTo(200);
                assertThat(sub.contentType).contains(MediaType.TEXT_EVENT_STREAM_VALUE);
                SseEvent initial = sub.nextEvent();
                assertThat(initial.name()).isEqualTo(TRACKING_EVENT_NAME);
                JsonNode data = objectMapper.readTree(initial.data());
                assertThat(data.get("order_id").asText()).isEqualTo(orderId.toString());
                assertThat(data.get("status").asText()).isEqualTo("READY");
                assertThat(data.get("rider_id").asText()).isEqualTo(riderId.toString());
            }
        }

        assertError(getTrack(orderId, signJwt(otherCustomerUserId, "CUSTOMER")), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(getTrack(orderId, signJwt(otherRestaurantUserId, "RESTAURANT")), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(getTrack(orderId, signJwt(otherRiderUserId, "RIDER")), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(getTrack(UUID.randomUUID(), signJwt(customerUserId, "CUSTOMER")),
                HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND");
    }

    @Test
    void sendsInitialStateWithoutFabricatedRiderLocationWhenUnassigned() throws Exception {
        UUID orderId = insertOrder("PLACED", "PENDING");

        try (SseSubscription sub = openStream(orderId, signJwt(customerUserId, "CUSTOMER"))) {
            assertThat(sub.statusCode).isEqualTo(200);
            SseEvent initial = sub.nextEvent();
            assertThat(initial.name()).isEqualTo(TRACKING_EVENT_NAME);
            JsonNode data = objectMapper.readTree(initial.data());
            assertThat(data.get("order_id").asText()).isEqualTo(orderId.toString());
            assertThat(data.get("status").asText()).isEqualTo("PLACED");
            assertThat(data.get("rider_id").isNull()).isTrue();
            assertThat(data.get("rider_lat").isNull()).isTrue();
            assertThat(data.get("rider_lng").isNull()).isTrue();
            assertThat(data.get("location_updated_at").isNull()).isTrue();
            assertThat(data.get("eta_available").asBoolean()).isFalse();
            assertThat(data.get("eta_minutes").isNull()).isTrue();
        }
    }

    @Test
    void includesProxyFriendlyHeadersOnTrackingStream() throws Exception {
        UUID orderId = insertOrder("PLACED", "PENDING");

        try (SseSubscription sub = openStream(orderId, signJwt(customerUserId, "CUSTOMER"))) {
            assertThat(sub.statusCode).isEqualTo(200);
            assertThat(sub.contentType).contains(MediaType.TEXT_EVENT_STREAM_VALUE);
            assertThat(sub.cacheControl).contains("no-cache");
            assertThat(sub.accelBuffering).isEqualTo("no");
        }
    }

    @Test
    void deliversLiveOrderStatusAndRiderLocationUpdatesToMultipleSubscribersWithIsolation() throws Exception {
        UUID orderA = insertOrder("PLACED", "SUCCEEDED");
        UUID orderB = insertOrder("PLACED", "SUCCEEDED");
        String customerToken = signJwt(customerUserId, "CUSTOMER");
        String restToken = signJwt(restaurantUserId, "RESTAURANT");
        String riderToken = signJwt(riderUserId, "RIDER");

        try (SseSubscription subA1 = openStream(orderA, customerToken);
                SseSubscription subA2 = openStream(orderA, restToken);
                SseSubscription subB = openStream(orderB, customerToken)) {
            assertThat(subA1.statusCode).isEqualTo(200);
            assertThat(subA2.statusCode).isEqualTo(200);
            assertThat(subB.statusCode).isEqualTo(200);
            assertThat(objectMapper.readTree(subA1.nextEvent().data()).get("status").asText()).isEqualTo("PLACED");
            assertThat(objectMapper.readTree(subA2.nextEvent().data()).get("status").asText()).isEqualTo("PLACED");
            assertThat(objectMapper.readTree(subB.nextEvent().data()).get("status").asText()).isEqualTo("PLACED");

            CompletableFuture<SseEvent> a1AcceptFuture = subA1.nextEventAsync();
            CompletableFuture<SseEvent> a2AcceptFuture = subA2.nextEventAsync();
            assertThat(postStatus(orderA, "ACCEPTED", restToken).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(objectMapper.readTree(a1AcceptFuture.get(10, TimeUnit.SECONDS).data()).get("status").asText())
                    .isEqualTo("ACCEPTED");
            assertThat(objectMapper.readTree(a2AcceptFuture.get(10, TimeUnit.SECONDS).data()).get("status").asText())
                    .isEqualTo("ACCEPTED");

            CompletableFuture<SseEvent> a1ReadyFuture = subA1.nextEventAsync();
            CompletableFuture<SseEvent> a2ReadyFuture = subA2.nextEventAsync();
            assertThat(postStatus(orderA, "READY", restToken).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(postStatus(orderA, "READY", restToken).getStatusCode()).isEqualTo(HttpStatus.OK);

            assertThat(objectMapper.readTree(a1ReadyFuture.get(10, TimeUnit.SECONDS).data()).get("status").asText())
                    .isEqualTo("READY");
            assertThat(objectMapper.readTree(a2ReadyFuture.get(10, TimeUnit.SECONDS).data()).get("status").asText())
                    .isEqualTo("READY");

            assignActiveRider(orderA, riderId);
            CompletableFuture<SseEvent> a1LocFuture = subA1.nextEventAsync();
            CompletableFuture<SseEvent> a2LocFuture = subA2.nextEventAsync();
            assertThat(postLocation(riderId, 17.402, 78.504, riderToken).getStatusCode()).isEqualTo(HttpStatus.OK);

            JsonNode a1Loc = objectMapper.readTree(a1LocFuture.get(10, TimeUnit.SECONDS).data());
            JsonNode a2Loc = objectMapper.readTree(a2LocFuture.get(10, TimeUnit.SECONDS).data());
            int expectedEta = new EtaCalculator()
                    .calculate("READY", riderId, 17.402, 78.504, FIXED_NOW, 17.40, 78.50, 17.42, 78.52, FIXED_NOW)
                    .etaMinutes();
            assertThat(a1Loc.get("rider_id").asText()).isEqualTo(riderId.toString());
            assertThat(a1Loc.get("rider_lat").asDouble()).isEqualTo(17.402);
            assertThat(a1Loc.get("rider_lng").asDouble()).isEqualTo(78.504);
            assertThat(a1Loc.get("eta_available").asBoolean()).isTrue();
            assertThat(a1Loc.get("eta_minutes").asInt()).isEqualTo(expectedEta).isPositive();
            assertThat(a2Loc.get("rider_lat").asDouble()).isEqualTo(17.402);
            assertThat(a2Loc.get("rider_lng").asDouble()).isEqualTo(78.504);
            assertThat(a2Loc.get("eta_available").asBoolean()).isTrue();
            assertThat(a2Loc.get("eta_minutes").asInt()).isEqualTo(expectedEta);

            CompletableFuture<SseEvent> bUpdateFuture = subB.nextEventAsync();
            assertThat(postStatus(orderB, "ACCEPTED", restToken).getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode bUpdate = objectMapper.readTree(bUpdateFuture.get(10, TimeUnit.SECONDS).data());
            assertThat(bUpdate.get("order_id").asText()).isEqualTo(orderB.toString());
            assertThat(bUpdate.get("status").asText()).isEqualTo("ACCEPTED");
        }
    }

    @Test
    void stopsDeliveringAfterSubscriberDisconnectWithoutAffectingOtherSubscribers() throws Exception {
        UUID orderId = insertOrder("PLACED", "SUCCEEDED");
        String customerToken = signJwt(customerUserId, "CUSTOMER");
        String restToken = signJwt(restaurantUserId, "RESTAURANT");

        SseSubscription disconnected = openStream(orderId, customerToken);
        assertThat(disconnected.statusCode).isEqualTo(200);
        assertThat(objectMapper.readTree(disconnected.nextEvent().data()).get("status").asText()).isEqualTo("PLACED");
        disconnected.close();

        try (SseSubscription active = openStream(orderId, restToken)) {
            assertThat(active.statusCode).isEqualTo(200);
            assertThat(objectMapper.readTree(active.nextEvent().data()).get("status").asText()).isEqualTo("PLACED");

            CompletableFuture<SseEvent> nextFuture = active.nextEventAsync();
            assertThat(postStatus(orderId, "ACCEPTED", restToken).getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode updated = objectMapper.readTree(nextFuture.get(10, TimeUnit.SECONDS).data());
            assertThat(updated.get("status").asText()).isEqualTo("ACCEPTED");
        }
    }

    @Test
    void marksEtaUnavailableWhenAssignedRiderLocationIsStaleOrOrderIsTerminal() throws Exception {
        UUID orderId = insertOrder("PICKED_UP", "SUCCEEDED");
        assignActiveRider(orderId, riderId);
        jdbcTemplate.update(
                "UPDATE riders SET last_latitude = 17.402, last_longitude = 78.504, location_updated_at = ? WHERE id = ?",
                OffsetDateTime.ofInstant(FIXED_NOW.minusSeconds(61), ZoneOffset.UTC), riderId);
        String customerToken = signJwt(customerUserId, "CUSTOMER");

        try (SseSubscription staleSub = openStream(orderId, customerToken)) {
            JsonNode staleData = objectMapper.readTree(staleSub.nextEvent().data());
            assertThat(staleData.get("rider_id").asText()).isEqualTo(riderId.toString());
            assertThat(staleData.get("eta_available").asBoolean()).isFalse();
            assertThat(staleData.get("eta_minutes").isNull()).isTrue();
        }

        jdbcTemplate.update(
                "UPDATE riders SET last_latitude = 17.402, last_longitude = 78.504, location_updated_at = ? WHERE id = ?",
                OffsetDateTime.ofInstant(FIXED_NOW.minusSeconds(10), ZoneOffset.UTC), riderId);
        int expectedEta = new EtaCalculator()
                .calculate("PICKED_UP", riderId, 17.402, 78.504, FIXED_NOW.minusSeconds(10),
                        17.40, 78.50, 17.42, 78.52, FIXED_NOW)
                .etaMinutes();
        try (SseSubscription freshSub = openStream(orderId, customerToken)) {
            JsonNode freshData = objectMapper.readTree(freshSub.nextEvent().data());
            assertThat(freshData.get("eta_available").asBoolean()).isTrue();
            assertThat(freshData.get("eta_minutes").asInt()).isEqualTo(expectedEta).isPositive();
        }

        jdbcTemplate.update("UPDATE orders SET status = 'DELIVERED' WHERE id = ?", orderId);
        try (SseSubscription deliveredSub = openStream(orderId, customerToken)) {
            JsonNode deliveredData = objectMapper.readTree(deliveredSub.nextEvent().data());
            assertThat(deliveredData.get("status").asText()).isEqualTo("DELIVERED");
            assertThat(deliveredData.get("eta_available").asBoolean()).isFalse();
            assertThat(deliveredData.get("eta_minutes").isNull()).isTrue();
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
        int status = connection.getResponseCode();
        String contentType = connection.getContentType();
        String cacheControl = connection.getHeaderField(HttpHeaders.CACHE_CONTROL);
        String accelBuffering = connection.getHeaderField("X-Accel-Buffering");
        if (status != 200) {
            connection.disconnect();
            throw new AssertionError("Expected 200 SSE stream but got " + status);
        }
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
        return new SseSubscription(status, contentType, cacheControl, accelBuffering, connection, reader);
    }

    private ResponseEntity<String> getTrack(UUID orderId, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.TEXT_EVENT_STREAM));
        headers.setBearerAuth(token);
        return restTemplate.exchange(
                "/api/orders/" + orderId + "/track", HttpMethod.GET, new HttpEntity<>(headers), String.class);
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

    private ResponseEntity<String> postLocation(UUID targetRiderId, double lat, double lng, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        return restTemplate.exchange(
                "/api/riders/" + targetRiderId + "/location",
                HttpMethod.POST,
                new HttpEntity<>("{\"lat\":" + lat + ",\"lng\":" + lng + "}", headers),
                String.class);
    }

    private void assertError(ResponseEntity<String> response, HttpStatus expectedStatus, String expectedCode)
            throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(expectedStatus);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("status").asInt()).isEqualTo(expectedStatus.value());
        assertThat(json.get("code").asText()).isEqualTo(expectedCode);
    }

    private UUID insertOrder(String status, String paymentStatus) {
        UUID orderId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC);
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total_amount, "
                        + "currency, delivery_latitude, delivery_longitude, idempotency_key, request_fingerprint, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 'INR', 17.42, 78.52, ?, ?, ?, ?)",
                orderId, customerId, restaurantId, status, paymentStatus, new BigDecimal("300.00"),
                "idem-" + orderId, "fp-" + orderId, now, now);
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

    private record SseEvent(String name, String data) {
    }

    private static final class SseSubscription implements Closeable {

        private final int statusCode;
        private final String contentType;
        private final String cacheControl;
        private final String accelBuffering;
        private final HttpURLConnection connection;
        private final BufferedReader reader;

        private SseSubscription(
                int statusCode,
                String contentType,
                String cacheControl,
                String accelBuffering,
                HttpURLConnection connection,
                BufferedReader reader) {
            this.statusCode = statusCode;
            this.contentType = contentType;
            this.cacheControl = cacheControl;
            this.accelBuffering = accelBuffering;
            this.connection = connection;
            this.reader = reader;
        }

        private CompletableFuture<SseEvent> nextEventAsync() {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return nextEvent();
                } catch (IOException exception) {
                    throw new IllegalStateException(exception);
                }
            });
        }

        private SseEvent nextEvent() throws IOException {
            String eventName = null;
            StringBuilder data = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    if (!data.isEmpty() || eventName != null) {
                        return new SseEvent(eventName, data.toString());
                    }
                    continue;
                }
                if (line.startsWith("event:")) {
                    eventName = line.substring("event:".length()).trim();
                } else if (line.startsWith("data:")) {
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
