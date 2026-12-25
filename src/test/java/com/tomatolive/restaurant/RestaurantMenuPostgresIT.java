package com.tomatolive.restaurant;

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
import java.util.UUID;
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
                "tomato.security.jwt-secret=" + RestaurantMenuPostgresIT.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-menu-webhook-secret",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "tomato.eval.actors-enabled=true",
                "spring.flyway.enabled=true"
        })
@Import(RestaurantMenuPostgresIT.FixedClockConfiguration.class)
class RestaurantMenuPostgresIT {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-25T08:00:00Z");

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

    private UUID customerUserId;
    private UUID restaurantId;
    private UUID itemOneId;
    private UUID itemTwoId;

    @BeforeEach
    void seedData() {
        cleanTables();
        customerUserId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID restaurantUserId = UUID.randomUUID();
        restaurantId = UUID.randomUUID();
        itemOneId = UUID.randomUUID();
        itemTwoId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC);

        insertUser(customerUserId, "menu-cust@example.com", "CUSTOMER");
        insertUser(restaurantUserId, "menu-rest@example.com", "RESTAURANT");
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                customerId, customerUserId, "Menu Customer");
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, 17.40, 78.50)",
                restaurantId, restaurantUserId, "Menu Bistro");
        insertMenuItem(itemOneId, restaurantId, "Classic Dosa", new BigDecimal("150.00"), true, now);
        insertMenuItem(itemTwoId, restaurantId, "Filter Coffee", new BigDecimal("60.00"), true, now);
    }

    @AfterEach
    void cleanTables() {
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
    void returnsRestaurantMenuForAuthenticatedCustomer() throws Exception {
        String customerToken = signJwt(customerUserId, "CUSTOMER");

        ResponseEntity<String> response = getJson("/api/restaurants/" + restaurantId + "/menu", customerToken);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("restaurantId").asText()).isEqualTo(restaurantId.toString());
        JsonNode items = json.get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("id").asText()).isEqualTo(itemOneId.toString());
        assertThat(items.get(0).get("name").asText()).isEqualTo("Classic Dosa");
        assertThat(new BigDecimal(items.get(0).get("price").asText())).isEqualByComparingTo("150.00");
        assertThat(items.get(0).get("available").asBoolean()).isTrue();
        assertThat(items.get(1).get("id").asText()).isEqualTo(itemTwoId.toString());
        assertThat(items.get(1).get("name").asText()).isEqualTo("Filter Coffee");
        assertThat(new BigDecimal(items.get(1).get("price").asText())).isEqualByComparingTo("60.00");
        assertThat(items.get(1).get("available").asBoolean()).isTrue();
    }

    @Test
    void isolatesMenuItemsPerRestaurantAndReturnsEmptyListWhenNoItemsExist() throws Exception {
        UUID otherRestaurantUserId = UUID.randomUUID();
        UUID otherRestaurantId = UUID.randomUUID();
        UUID emptyRestaurantUserId = UUID.randomUUID();
        UUID emptyRestaurantId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(FIXED_NOW, ZoneOffset.UTC);

        insertUser(otherRestaurantUserId, "other-menu-rest@example.com", "RESTAURANT");
        insertUser(emptyRestaurantUserId, "empty-menu-rest@example.com", "RESTAURANT");
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, 17.41, 78.51)",
                otherRestaurantId, otherRestaurantUserId, "Other Bistro");
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, 17.42, 78.52)",
                emptyRestaurantId, emptyRestaurantUserId, "Empty Bistro");
        insertMenuItem(UUID.randomUUID(), otherRestaurantId, "Other Dish", new BigDecimal("250.00"), true, now);

        String customerToken = signJwt(customerUserId, "CUSTOMER");
        ResponseEntity<String> menuResponse = getJson("/api/restaurants/" + restaurantId + "/menu", customerToken);
        assertThat(menuResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode menuJson = objectMapper.readTree(menuResponse.getBody());
        assertThat(menuJson.get("items")).hasSize(2);
        assertThat(menuResponse.getBody()).doesNotContain("Other Dish");

        ResponseEntity<String> emptyResponse =
                getJson("/api/restaurants/" + emptyRestaurantId + "/menu", customerToken);
        assertThat(emptyResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode emptyJson = objectMapper.readTree(emptyResponse.getBody());
        assertThat(emptyJson.get("restaurantId").asText()).isEqualTo(emptyRestaurantId.toString());
        assertThat(emptyJson.get("items")).isEmpty();
    }

    @Test
    void rejectsUnknownMalformedAndUnauthenticatedMenuRequests() throws Exception {
        String customerToken = signJwt(customerUserId, "CUSTOMER");

        assertError(getJson("/api/restaurants/" + UUID.randomUUID() + "/menu", customerToken),
                HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND");
        assertError(getJson("/api/restaurants/not-a-uuid/menu", customerToken),
                HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
        assertError(getJson("/api/restaurants/" + restaurantId + "/menu", null),
                HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
    }

    @Test
    void retrievesSeededMenuFromEvalActorsAndCreatesOrderUsingReturnedIds() throws Exception {
        String bootstrapBody = """
                {"riders":1,"restaurants":1,"customers":1,"near":{"lat":17.385,"lng":78.4867},"rider_capacity":2}
                """;
        ResponseEntity<String> bootstrapResp =
                postJson("/api/eval/actors", bootstrapBody, null, null);
        assertThat(bootstrapResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode actors = objectMapper.readTree(bootstrapResp.getBody());
        UUID seededRestaurantId = UUID.fromString(actors.get("restaurants").get(0).get("id").asText());
        String customerToken = actors.get("customers").get(0).get("token").asText();

        ResponseEntity<String> menuResp =
                getJson("/api/restaurants/" + seededRestaurantId + "/menu", customerToken);
        assertThat(menuResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode menuItems = objectMapper.readTree(menuResp.getBody()).get("items");
        assertThat(menuItems).hasSize(2);
        String dosaId = menuItems.get(0).get("id").asText();
        String coffeeId = menuItems.get(1).get("id").asText();

        String orderBody = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.40,
                  "deliveryLongitude": 78.50,
                  "items": [
                    {"menuItemId": "%s", "quantity": 1},
                    {"menuItemId": "%s", "quantity": 1}
                  ]
                }
                """.formatted(seededRestaurantId, dosaId, coffeeId);
        ResponseEntity<String> orderResp = postJson("/api/orders", orderBody, customerToken, "menu-order-key");
        assertThat(orderResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode orderJson = objectMapper.readTree(orderResp.getBody());
        assertThat(new BigDecimal(orderJson.get("totalAmount").asText())).isEqualByComparingTo("210.00");
    }

    private ResponseEntity<String> postJson(String path, String body, String token, String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return restTemplate.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private void assertError(ResponseEntity<String> response, HttpStatus expectedStatus, String expectedCode)
            throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(expectedStatus);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("status").asInt()).isEqualTo(expectedStatus.value());
        assertThat(json.get("code").asText()).isEqualTo(expectedCode);
    }

    private ResponseEntity<String> getJson(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private void insertUser(UUID id, String email, String role) {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)",
                id, email, "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu", role);
    }

    private void insertMenuItem(
            UUID id,
            UUID targetRestaurantId,
            String name,
            BigDecimal price,
            boolean available,
            OffsetDateTime createdAt) {
        jdbcTemplate.update(
                "INSERT INTO menu_items (id, restaurant_id, name, price, available, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, targetRestaurantId, name, price, available, createdAt, createdAt);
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
