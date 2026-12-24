package com.tomatolive.rider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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
import org.springframework.dao.DataIntegrityViolationException;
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
                "tomato.security.jwt-secret=" + RiderStatePostgresIT.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "spring.flyway.enabled=true"
        })
@Import(RiderStatePostgresIT.MutableClockConfiguration.class)
class RiderStatePostgresIT {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final Instant BASE_INSTANT = Instant.parse("2026-12-24T14:00:00Z");
    private static final String AVAILABILITY_PATH = "/api/riders/me/availability";
    private static final String LOCATION_PATH = "/api/riders/me/location";

    static class MutableClock extends Clock {

        private final AtomicReference<Instant> current = new AtomicReference<>(BASE_INSTANT);

        void setInstant(Instant instant) {
            current.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @TestConfiguration
    static class MutableClockConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock();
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

    @Autowired
    private MutableClock clock;

    private UUID riderAUserId;
    private UUID riderAId;
    private UUID riderBUserId;
    private UUID riderBId;

    @BeforeEach
    void seedRiders() {
        cleanTables();
        clock.setInstant(BASE_INSTANT);
        riderAUserId = UUID.randomUUID();
        riderAId = UUID.randomUUID();
        riderBUserId = UUID.randomUUID();
        riderBId = UUID.randomUUID();

        insertUser(riderAUserId, "rider-a@example.com", "RIDER");
        insertUser(riderBUserId, "rider-b@example.com", "RIDER");
        insertRider(riderAId, riderAUserId, "Rider A", true);
        insertRider(riderBId, riderBUserId, "Rider B", false);
    }

    @AfterEach
    void cleanTables() {
        jdbcTemplate.execute("DELETE FROM riders");
        jdbcTemplate.execute("DELETE FROM users");
    }

    @Test
    void returnsNotFoundForAuthenticatedRiderWithoutProfile() throws Exception {
        UUID orphanUserId = UUID.randomUUID();
        insertUser(orphanUserId, "orphan-rider@example.com", "RIDER");
        String token = signJwt(orphanUserId, "RIDER");

        ResponseEntity<String> availability = putJson(AVAILABILITY_PATH, "{\"available\":true}", token);
        ResponseEntity<String> location = putJson(LOCATION_PATH, "{\"latitude\":17.4,\"longitude\":78.5}", token);

        assertError(availability, HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND");
        assertError(location, HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND");
    }

    @Test
    void persistsAvailabilityTransitionsIdempotentlyAndKeepsMissingLocationOffline() throws Exception {
        String token = signJwt(riderAUserId, "RIDER");

        JsonNode stayTrue = assertOkJson(putJson(AVAILABILITY_PATH, "{\"available\":true}", token));
        assertThat(stayTrue.get("riderId").asText()).isEqualTo(riderAId.toString());
        assertThat(stayTrue.get("available").asBoolean()).isTrue();
        assertThat(stayTrue.get("online").asBoolean()).isFalse();
        assertThat(stayTrue.get("latitude").isNull()).isTrue();
        assertThat(stayTrue.get("longitude").isNull()).isTrue();
        assertThat(stayTrue.get("locationUpdatedAt").isNull()).isTrue();

        JsonNode setFalse = assertOkJson(putJson(AVAILABILITY_PATH, "{\"available\":false}", token));
        assertThat(setFalse.get("available").asBoolean()).isFalse();
        assertThat(setFalse.get("online").asBoolean()).isFalse();

        JsonNode repeatFalse = assertOkJson(putJson(AVAILABILITY_PATH, "{\"available\":false}", token));
        assertThat(repeatFalse.get("available").asBoolean()).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT available FROM riders WHERE id = ?", Boolean.class, riderAId)).isFalse();

        JsonNode setTrue = assertOkJson(putJson(AVAILABILITY_PATH, "{\"available\":true}", token));
        assertThat(setTrue.get("available").asBoolean()).isTrue();
        assertThat(setTrue.get("online").asBoolean()).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT available FROM riders WHERE id = ?", Boolean.class, riderAId)).isTrue();
    }

    @Test
    void persistsLocationWithServerTimestampAndIgnoresSpoofedFields() throws Exception {
        String token = signJwt(riderAUserId, "RIDER");
        String body = """
                {
                  "riderId": "%s",
                  "available": false,
                  "timestamp": "2020-01-01T00:00:00Z",
                  "locationUpdatedAt": "2020-01-01T00:00:00Z",
                  "latitude": 17.385,
                  "longitude": 78.4867
                }
                """.formatted(riderBId);

        JsonNode json = assertOkJson(putJson(LOCATION_PATH, body, token));
        assertThat(json.get("riderId").asText()).isEqualTo(riderAId.toString());
        assertThat(json.get("available").asBoolean()).isTrue();
        assertThat(json.get("online").asBoolean()).isTrue();
        assertThat(json.get("latitude").asDouble()).isEqualTo(17.385);
        assertThat(json.get("longitude").asDouble()).isEqualTo(78.4867);
        assertThat(Instant.parse(json.get("locationUpdatedAt").asText())).isEqualTo(BASE_INSTANT);

        Map<String, Object> riderARow = jdbcTemplate.queryForMap(
                "SELECT available, active_assignments, reserved_offers, last_latitude, last_longitude, location_updated_at "
                        + "FROM riders WHERE id = ?",
                riderAId);
        assertThat(riderARow.get("available")).isEqualTo(true);
        assertThat(riderARow.get("active_assignments")).isEqualTo(0);
        assertThat(riderARow.get("reserved_offers")).isEqualTo(0);
        assertThat(riderARow.get("last_latitude")).isEqualTo(17.385);
        assertThat(riderARow.get("last_longitude")).isEqualTo(78.4867);
        assertThat(((java.sql.Timestamp) riderARow.get("location_updated_at")).toInstant()).isEqualTo(BASE_INSTANT);

        Map<String, Object> riderBRow = jdbcTemplate.queryForMap(
                "SELECT available, last_latitude, last_longitude, location_updated_at FROM riders WHERE id = ?",
                riderBId);
        assertThat(riderBRow.get("available")).isEqualTo(false);
        assertThat(riderBRow.get("last_latitude")).isNull();
        assertThat(riderBRow.get("last_longitude")).isNull();
        assertThat(riderBRow.get("location_updated_at")).isNull();
    }

    @Test
    void evaluatesExactlySixtySecondOnlineFreshnessBoundary() throws Exception {
        String token = signJwt(riderAUserId, "RIDER");

        JsonNode initial = assertOkJson(putJson(LOCATION_PATH, "{\"latitude\":17.4,\"longitude\":78.5}", token));
        assertThat(initial.get("online").asBoolean()).isTrue();

        clock.setInstant(BASE_INSTANT.plusSeconds(59));
        JsonNode at59s = assertOkJson(putJson(AVAILABILITY_PATH, "{\"available\":true}", token));
        assertThat(at59s.get("online").asBoolean()).isTrue();

        clock.setInstant(BASE_INSTANT.plusSeconds(60));
        JsonNode at60s = assertOkJson(putJson(AVAILABILITY_PATH, "{\"available\":true}", token));
        assertThat(at60s.get("online").asBoolean()).isTrue();

        clock.setInstant(BASE_INSTANT.plus(Duration.ofSeconds(60).plusMillis(1)));
        JsonNode past60s = assertOkJson(putJson(AVAILABILITY_PATH, "{\"available\":true}", token));
        assertThat(past60s.get("online").asBoolean()).isFalse();

        clock.setInstant(BASE_INSTANT.plusSeconds(61));
        JsonNode refreshed = assertOkJson(putJson(LOCATION_PATH, "{\"latitude\":17.41,\"longitude\":78.51}", token));
        assertThat(refreshed.get("online").asBoolean()).isTrue();
        assertThat(Instant.parse(refreshed.get("locationUpdatedAt").asText())).isEqualTo(BASE_INSTANT.plusSeconds(61));
    }

    @Test
    void rejectsInvalidRequestsWithoutMutatingPersistedState() throws Exception {
        UUID customerUserId = UUID.randomUUID();
        insertUser(customerUserId, "rider-state-customer@example.com", "CUSTOMER");
        String customerToken = signJwt(customerUserId, "CUSTOMER");
        String riderToken = signJwt(riderAUserId, "RIDER");

        assertError(putJson(AVAILABILITY_PATH, "{\"available\":false}", customerToken), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(putJson(LOCATION_PATH, "{\"latitude\":95.0,\"longitude\":78.5}", riderToken),
                HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
        assertError(putJson(AVAILABILITY_PATH, "{\"available\":null}", riderToken),
                HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT available, last_latitude, last_longitude, location_updated_at FROM riders WHERE id = ?",
                riderAId);
        assertThat(row.get("available")).isEqualTo(true);
        assertThat(row.get("last_latitude")).isNull();
        assertThat(row.get("last_longitude")).isNull();
        assertThat(row.get("location_updated_at")).isNull();
    }

    @Test
    void handlesConcurrentLocationUpdatesWithoutTornCoordinates() throws Exception {
        String token = signJwt(riderAUserId, "RIDER");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<ResponseEntity<String>> first = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return putJson(LOCATION_PATH, "{\"latitude\":17.40,\"longitude\":78.40}", token);
            });
            Future<ResponseEntity<String>> second = executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return putJson(LOCATION_PATH, "{\"latitude\":17.50,\"longitude\":78.50}", token);
            });

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            assertThat(first.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(second.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT last_latitude, last_longitude, location_updated_at FROM riders WHERE id = ?",
                riderAId);
        double lat = (double) row.get("last_latitude");
        double lon = (double) row.get("last_longitude");
        assertThat(List.of(List.of(17.40, 78.40), List.of(17.50, 78.50)))
                .contains(List.of(lat, lon));
        assertThat(row.get("location_updated_at")).isNotNull();
    }

    @Test
    void enforcesDatabaseLocationBoundsAndAllOrNoneConstraint() {
        assertCheckViolation(() -> jdbcTemplate.update(
                "UPDATE riders SET last_latitude = 17.4, last_longitude = NULL, location_updated_at = NULL WHERE id = ?",
                riderAId));
        assertCheckViolation(() -> jdbcTemplate.update(
                "UPDATE riders SET last_latitude = 17.4, last_longitude = 78.5, location_updated_at = NULL WHERE id = ?",
                riderAId));
        assertCheckViolation(() -> jdbcTemplate.update(
                "UPDATE riders SET last_latitude = 91.0, last_longitude = 78.5, location_updated_at = NOW() WHERE id = ?",
                riderAId));
        assertCheckViolation(() -> jdbcTemplate.update(
                "UPDATE riders SET last_latitude = 17.4, last_longitude = -181.0, location_updated_at = NOW() WHERE id = ?",
                riderAId));
        assertCheckViolation(() -> jdbcTemplate.update(
                "UPDATE riders SET last_latitude = 'NaN'::double precision, last_longitude = 78.5, location_updated_at = NOW() WHERE id = ?",
                riderAId));
    }

    @Test
    void persistsLocationViaEvaluatorEndpointWithLatLngServerTimestampAndFreshness() throws Exception {
        String token = signJwt(riderAUserId, "RIDER");
        String body = """
                {
                  "lat": 17.385,
                  "lng": 78.486,
                  "timestamp": "2020-01-01T00:00:00Z",
                  "locationUpdatedAt": "2020-01-01T00:00:00Z",
                  "available": false
                }
                """;

        JsonNode initial = assertOkJson(postJson("/api/riders/" + riderAId + "/location", body, token));
        assertThat(initial.get("riderId").asText()).isEqualTo(riderAId.toString());
        assertThat(initial.get("available").asBoolean()).isTrue();
        assertThat(initial.get("online").asBoolean()).isTrue();
        assertThat(initial.get("latitude").asDouble()).isEqualTo(17.385);
        assertThat(initial.get("longitude").asDouble()).isEqualTo(78.486);
        assertThat(Instant.parse(initial.get("locationUpdatedAt").asText())).isEqualTo(BASE_INSTANT);

        Map<String, Object> riderARow = jdbcTemplate.queryForMap(
                "SELECT available, active_assignments, reserved_offers, last_latitude, last_longitude, location_updated_at "
                        + "FROM riders WHERE id = ?",
                riderAId);
        assertThat(riderARow.get("available")).isEqualTo(true);
        assertThat(riderARow.get("active_assignments")).isEqualTo(0);
        assertThat(riderARow.get("reserved_offers")).isEqualTo(0);
        assertThat(riderARow.get("last_latitude")).isEqualTo(17.385);
        assertThat(riderARow.get("last_longitude")).isEqualTo(78.486);
        assertThat(((java.sql.Timestamp) riderARow.get("location_updated_at")).toInstant()).isEqualTo(BASE_INSTANT);

        clock.setInstant(BASE_INSTANT.plusSeconds(60));
        JsonNode at60s = assertOkJson(putJson(AVAILABILITY_PATH, "{\"available\":true}", token));
        assertThat(at60s.get("online").asBoolean()).isTrue();

        clock.setInstant(BASE_INSTANT.plus(Duration.ofSeconds(60).plusMillis(1)));
        JsonNode past60s = assertOkJson(putJson(AVAILABILITY_PATH, "{\"available\":true}", token));
        assertThat(past60s.get("online").asBoolean()).isFalse();
    }

    @Test
    void rejectsCrossRiderUpdateViaEvaluatorEndpointWithForbidden() throws Exception {
        String token = signJwt(riderAUserId, "RIDER");

        ResponseEntity<String> response = postJson(
                "/api/riders/" + riderBId + "/location",
                "{\"lat\":17.385,\"lng\":78.486}",
                token);

        assertError(response, HttpStatus.FORBIDDEN, "FORBIDDEN");

        Map<String, Object> riderARow = jdbcTemplate.queryForMap(
                "SELECT last_latitude, last_longitude, location_updated_at FROM riders WHERE id = ?",
                riderAId);
        Map<String, Object> riderBRow = jdbcTemplate.queryForMap(
                "SELECT available, last_latitude, last_longitude, location_updated_at FROM riders WHERE id = ?",
                riderBId);
        assertThat(riderARow.get("last_latitude")).isNull();
        assertThat(riderARow.get("last_longitude")).isNull();
        assertThat(riderARow.get("location_updated_at")).isNull();
        assertThat(riderBRow.get("available")).isEqualTo(false);
        assertThat(riderBRow.get("last_latitude")).isNull();
        assertThat(riderBRow.get("last_longitude")).isNull();
        assertThat(riderBRow.get("location_updated_at")).isNull();
    }

    @Test
    void returnsNotFoundForAuthenticatedRiderWithoutProfileOnEvaluatorEndpoint() throws Exception {
        UUID orphanUserId = UUID.randomUUID();
        insertUser(orphanUserId, "orphan-eval-rider@example.com", "RIDER");
        String token = signJwt(orphanUserId, "RIDER");

        ResponseEntity<String> response = postJson(
                "/api/riders/" + riderAId + "/location",
                "{\"lat\":17.385,\"lng\":78.486}",
                token);

        assertError(response, HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT last_latitude FROM riders WHERE id = ?", Double.class, riderAId)).isNull();
    }

    @Test
    void returnsNotFoundForNonexistentRiderIdWhenCallerHasProfile() throws Exception {
        String token = signJwt(riderAUserId, "RIDER");
        UUID nonexistentRiderId = UUID.randomUUID();

        ResponseEntity<String> response = postJson(
                "/api/riders/" + nonexistentRiderId + "/location",
                "{\"lat\":17.385,\"lng\":78.486}",
                token);

        assertError(response, HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT last_latitude FROM riders WHERE id = ?", Double.class, riderAId)).isNull();
    }

    @Test
    void rejectsNonRiderRoleOnEvaluatorEndpointWithoutMutatingState() throws Exception {
        UUID customerUserId = UUID.randomUUID();
        insertUser(customerUserId, "eval-customer@example.com", "CUSTOMER");
        String customerToken = signJwt(customerUserId, "CUSTOMER");

        ResponseEntity<String> response = postJson(
                "/api/riders/" + riderAId + "/location",
                "{\"lat\":17.385,\"lng\":78.486}",
                customerToken);

        assertError(response, HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT last_latitude FROM riders WHERE id = ?", Double.class, riderAId)).isNull();
    }

    private void assertCheckViolation(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasRootCauseInstanceOf(SQLException.class)
                .satisfies(error -> {
                    SQLException sqlException = (SQLException) error.getCause();
                    assertThat(sqlException.getSQLState()).isEqualTo("23514");
                });
    }

    private void insertUser(UUID id, String email, String role) {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)",
                id,
                email,
                "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu",
                role);
    }

    private void insertRider(UUID id, UUID userId, String name, boolean available) {
        jdbcTemplate.update(
                "INSERT INTO riders (id, user_id, name, available) VALUES (?, ?, ?, ?)",
                id,
                userId,
                name,
                available);
    }

    private ResponseEntity<String> putJson(String path, String body, String bearerToken) {
        return sendJson(HttpMethod.PUT, path, body, bearerToken);
    }

    private ResponseEntity<String> postJson(String path, String body, String bearerToken) {
        return sendJson(HttpMethod.POST, path, body, bearerToken);
    }

    private ResponseEntity<String> sendJson(HttpMethod method, String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.setBearerAuth(bearerToken);
        }
        return restTemplate.exchange(path, method, new HttpEntity<>(body, headers), String.class);
    }

    private JsonNode assertOkJson(ResponseEntity<String> response) throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return objectMapper.readTree(response.getBody());
    }

    private void assertError(ResponseEntity<String> response, HttpStatus expectedStatus, String expectedCode)
            throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(expectedStatus);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("status").asInt()).isEqualTo(expectedStatus.value());
        assertThat(json.get("code").asText()).isEqualTo(expectedCode);
    }

    private String signJwt(UUID userId, String role) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(userId.toString())
                .claim("role", role)
                .issueTime(Date.from(clock.instant()))
                .expirationTime(Date.from(clock.instant().plusSeconds(3600)))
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
