package com.tomatolive.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
                "tomato.security.jwt-secret=" + EvaluatorActorBootstrapPostgresIT.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "tomato.eval.actors-enabled=true",
                "spring.flyway.enabled=true"
        })
@Import(EvaluatorActorBootstrapPostgresIT.FixedClockConfiguration.class)
class EvaluatorActorBootstrapPostgresIT {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T18:00:00Z");
    private static final String EVAL_ACTORS_PATH = "/api/eval/actors";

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
    void createsRequestedActorsWithValidRolesLocationsCapacityAndWorkingJwtTokens() throws Exception {
        String body = """
                {
                  "riders": 3,
                  "restaurants": 2,
                  "customers": 2,
                  "near": {
                    "lat": 17.385,
                    "lng": 78.4867
                  },
                  "rider_capacity": 2
                }
                """;

        ResponseEntity<String> response = postJson(EVAL_ACTORS_PATH, body, null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody())
                .doesNotContain(TEST_JWT_SECRET)
                .doesNotContain("password");

        JsonNode json = objectMapper.readTree(response.getBody());
        JsonNode riders = json.get("riders");
        JsonNode restaurants = json.get("restaurants");
        JsonNode customers = json.get("customers");
        assertThat(riders).hasSize(3);
        assertThat(restaurants).hasSize(2);
        assertThat(customers).hasSize(2);

        assertThat(countTable("users")).isEqualTo(7);
        assertThat(countTable("riders")).isEqualTo(3);
        assertThat(countTable("restaurants")).isEqualTo(2);
        assertThat(countTable("customers")).isEqualTo(2);

        for (JsonNode rider : riders) {
            UUID riderId = UUID.fromString(rider.get("id").asText());
            UUID userId = UUID.fromString(rider.get("user_id").asText());
            String token = rider.get("token").asText();
            assertThat(rider.has("capacity")).isTrue();
            assertThat(rider.get("capacity").asInt()).isEqualTo(2);
            assertThat(userRole(userId)).isEqualTo("RIDER");

            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "SELECT user_id, capacity, active_assignments, reserved_offers, available, "
                            + "last_latitude, last_longitude, location_updated_at FROM riders WHERE id = ?",
                    riderId);
            assertThat(row.get("user_id")).isEqualTo(userId);
            assertThat(row.get("capacity")).isEqualTo(rider.get("capacity").asInt());
            assertThat(row.get("active_assignments")).isEqualTo(0);
            assertThat(row.get("reserved_offers")).isEqualTo(0);
            assertThat(row.get("available")).isEqualTo(true);
            assertThat((double) row.get("last_latitude")).isEqualTo(17.385);
            assertThat((double) row.get("last_longitude")).isEqualTo(78.4867);
            assertThat(row.get("location_updated_at")).isNotNull();

            ResponseEntity<String> offersResponse = getWithBearer("/api/riders/" + riderId + "/offers", token);
            assertThat(offersResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        for (JsonNode restaurant : restaurants) {
            UUID restaurantId = UUID.fromString(restaurant.get("id").asText());
            UUID userId = UUID.fromString(restaurant.get("user_id").asText());
            String token = restaurant.get("token").asText();
            assertThat(userRole(userId)).isEqualTo("RESTAURANT");
            assertThat(restaurant.has("capacity")).isFalse();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT user_id FROM restaurants WHERE id = ?", UUID.class, restaurantId)).isEqualTo(userId);
            ResponseEntity<String> forbiddenOffers = getWithBearer(
                    "/api/riders/" + riders.get(0).get("id").asText() + "/offers", token);
            assertThat(forbiddenOffers.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }

        for (JsonNode customer : customers) {
            UUID customerId = UUID.fromString(customer.get("id").asText());
            UUID userId = UUID.fromString(customer.get("user_id").asText());
            String token = customer.get("token").asText();
            assertThat(userRole(userId)).isEqualTo("CUSTOMER");
            assertThat(customer.has("capacity")).isFalse();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT user_id FROM customers WHERE id = ?", UUID.class, customerId)).isEqualTo(userId);
            ResponseEntity<String> orderNotFound = getWithBearer("/api/orders/" + UUID.randomUUID(), token);
            assertThat(orderNotFound.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        }
    }

    @Test
    void repeatedBootstrapCallsCreateIsolatedActorSets() throws Exception {
        String body = """
                {"riders":2,"restaurants":1,"customers":1,"near":{"lat":17.385,"lng":78.4867},"rider_capacity":1}
                """;

        ResponseEntity<String> firstResponse = postJson(EVAL_ACTORS_PATH, body, null);
        assertThat(firstResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<String> secondResponse = postJson(EVAL_ACTORS_PATH, body, null);
        assertThat(secondResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode first = objectMapper.readTree(firstResponse.getBody());
        JsonNode second = objectMapper.readTree(secondResponse.getBody());

        Set<String> ids = new HashSet<>();
        Set<String> userIds = new HashSet<>();
        for (JsonNode batch : new JsonNode[]{first, second}) {
            for (String key : new String[]{"riders", "restaurants", "customers"}) {
                for (JsonNode actor : batch.get(key)) {
                    assertThat(ids.add(actor.get("id").asText())).isTrue();
                    assertThat(userIds.add(actor.get("user_id").asText())).isTrue();
                }
            }
        }
        assertThat(countTable("users")).isEqualTo(8);
        assertThat(countTable("riders")).isEqualTo(4);
        assertThat(countTable("restaurants")).isEqualTo(2);
        assertThat(countTable("customers")).isEqualTo(2);
    }

    @Test
    void createsOneHundredRidersInSingleBootstrapRequestWithIdsTokensAndCapacity() throws Exception {
        String body = """
                {"riders":100,"restaurants":0,"customers":0,"near":{"lat":17.385,"lng":78.4867},"rider_capacity":2}
                """;

        ResponseEntity<String> response = postJson(EVAL_ACTORS_PATH, body, null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody())
                .doesNotContain(TEST_JWT_SECRET)
                .doesNotContain("password");

        JsonNode json = objectMapper.readTree(response.getBody());
        JsonNode riders = json.get("riders");
        assertThat(riders).hasSize(100);
        assertThat(json.get("restaurants")).isEmpty();
        assertThat(json.get("customers")).isEmpty();

        Set<String> riderIds = new HashSet<>();
        Set<String> userIds = new HashSet<>();
        Set<String> tokens = new HashSet<>();
        for (JsonNode rider : riders) {
            assertThat(riderIds.add(rider.get("id").asText())).isTrue();
            assertThat(userIds.add(rider.get("user_id").asText())).isTrue();
            String token = rider.get("token").asText();
            assertThat(token).isNotBlank();
            assertThat(tokens.add(token)).isTrue();
            assertThat(rider.has("capacity")).isTrue();
            assertThat(rider.get("capacity").asInt()).isEqualTo(2);
        }

        assertThat(countTable("users")).isEqualTo(100);
        assertThat(countTable("riders")).isEqualTo(100);
        Integer validRiderRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM riders WHERE capacity = 2 AND available = TRUE AND location_updated_at IS NOT NULL",
                Integer.class);
        assertThat(validRiderRows).isEqualTo(100);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"riders\":-1,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":17.385,\"lng\":78.4867},\"rider_capacity\":2}",
            "{\"riders\":101,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":17.385,\"lng\":78.4867},\"rider_capacity\":2}",
            "{\"riders\":1,\"restaurants\":-1,\"customers\":1,\"near\":{\"lat\":17.385,\"lng\":78.4867},\"rider_capacity\":2}",
            "{\"riders\":1,\"restaurants\":1,\"customers\":-1,\"near\":{\"lat\":17.385,\"lng\":78.4867},\"rider_capacity\":2}",
            "{\"riders\":1,\"restaurants\":1,\"customers\":1,\"rider_capacity\":2}",
            "{\"riders\":1,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":91.0,\"lng\":78.4867},\"rider_capacity\":2}",
            "{\"riders\":1,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":\"NaN\",\"lng\":78.4867},\"rider_capacity\":2}",
            "{\"riders\":1,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":17.385,\"lng\":78.4867},\"rider_capacity\":0}",
            "{\"riders\":1,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":17.385,\"lng\":78.4867},\"rider_capacity\":3}",
            "{not-json"
    })
    void rejectsInvalidBootstrapPayloadsWithoutCreatingActors(String body) throws Exception {
        ResponseEntity<String> response = postJson(EVAL_ACTORS_PATH, body, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("code").asText()).isEqualTo("VALIDATION_ERROR");
        assertThat(countTable("users")).isZero();
    }

    @Test
    void rollsBackAllActorsWhenCreationFailsMidBootstrap() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String seqName = "tmp_eval_fail_seq_" + suffix;
        String fnName = "tmp_eval_fail_fn_" + suffix;
        String triggerName = "tmp_eval_fail_trg_" + suffix;
        jdbcTemplate.execute("CREATE SEQUENCE " + seqName);
        jdbcTemplate.execute(
                "CREATE FUNCTION " + fnName + "() RETURNS trigger AS $$ "
                        + "BEGIN IF nextval('" + seqName + "') = 2 THEN "
                        + "RAISE EXCEPTION 'simulated bootstrap rider insert failure'; "
                        + "END IF; RETURN NEW; END; $$ LANGUAGE plpgsql");
        jdbcTemplate.execute(
                "CREATE TRIGGER " + triggerName + " BEFORE INSERT ON riders "
                        + "FOR EACH ROW EXECUTE FUNCTION " + fnName + "()");
        try {
            String body = """
                    {"riders":2,"restaurants":1,"customers":1,"near":{"lat":17.385,"lng":78.4867},"rider_capacity":2}
                    """;
            ResponseEntity<String> response = postJson(EVAL_ACTORS_PATH, body, null);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            Long triggerCalls = jdbcTemplate.queryForObject("SELECT last_value FROM " + seqName, Long.class);
            assertThat(triggerCalls).isEqualTo(2L);
            assertThat(countTable("users")).isZero();
            assertThat(countTable("riders")).isZero();
            assertThat(countTable("restaurants")).isZero();
            assertThat(countTable("customers")).isZero();
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + triggerName + " ON riders");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + fnName + "()");
            jdbcTemplate.execute("DROP SEQUENCE IF EXISTS " + seqName);
        }
    }

    private ResponseEntity<String> postJson(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.setBearerAuth(bearerToken);
        }
        return restTemplate.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> getWithBearer(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private int countTable(String tableName) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + tableName, Integer.class);
    }

    private String userRole(UUID userId) {
        return jdbcTemplate.queryForObject("SELECT role FROM users WHERE id = ?", String.class, userId);
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return value;
    }
}
