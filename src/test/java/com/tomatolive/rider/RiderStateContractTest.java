package com.tomatolive.rider;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.UUID;
import org.junit.jupiter.api.Test;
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

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=" + RiderStateContractTest.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "tomato.database.url=jdbc:postgresql://localhost:5432/tomatolive",
                "tomato.database.username=test-db-user",
                "tomato.database.password=test-only-db-password",
                "management.health.db.enabled=false",
                "management.health.redis.enabled=false",
                "spring.flyway.enabled=false"
        })
@Import(RiderStateContractTest.FixedClockConfiguration.class)
class RiderStateContractTest {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T14:00:00Z");
    private static final String AVAILABILITY_PATH = "/api/riders/me/availability";
    private static final String LOCATION_PATH = "/api/riders/me/location";

    @TestConfiguration
    static class FixedClockConfiguration {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void rejectsUnauthenticatedRequestsForAvailabilityAndLocation() throws Exception {
        ResponseEntity<String> availability = putJson(AVAILABILITY_PATH, "{\"available\":true}", null);
        ResponseEntity<String> location = putJson(LOCATION_PATH, "{\"latitude\":17.4,\"longitude\":78.5}", null);

        assertError(availability, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        assertError(location, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CUSTOMER", "RESTAURANT", "ADMIN"})
    void rejectsNonRiderRolesForAvailabilityAndLocation(String role) throws Exception {
        String token = signJwt(UUID.randomUUID(), role);

        ResponseEntity<String> availability = putJson(AVAILABILITY_PATH, "{\"available\":true}", token);
        ResponseEntity<String> location = putJson(LOCATION_PATH, "{\"latitude\":17.4,\"longitude\":78.5}", token);

        assertError(availability, HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(location, HttpStatus.FORBIDDEN, "FORBIDDEN");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"available\":null}", "{not-json"})
    void rejectsInvalidAvailabilityPayloadWithValidationError(String body) throws Exception {
        String token = signJwt(UUID.randomUUID(), "RIDER");

        ResponseEntity<String> response = putJson(AVAILABILITY_PATH, body, token);

        assertError(response, HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"latitude\":null,\"longitude\":78.5}",
            "{\"latitude\":17.4,\"longitude\":null}",
            "{\"latitude\":-90.01,\"longitude\":78.5}",
            "{\"latitude\":90.01,\"longitude\":78.5}",
            "{\"latitude\":17.4,\"longitude\":-180.01}",
            "{\"latitude\":17.4,\"longitude\":180.01}",
            "{\"latitude\":\"NaN\",\"longitude\":78.5}",
            "{\"latitude\":\"Infinity\",\"longitude\":78.5}",
            "{\"latitude\":17.4,\"longitude\":\"-Infinity\"}",
            "{not-json"
    })
    void rejectsInvalidLocationPayloadWithValidationError(String body) throws Exception {
        String token = signJwt(UUID.randomUUID(), "RIDER");

        ResponseEntity<String> response = putJson(LOCATION_PATH, body, token);

        assertError(response, HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
    }

    @Test
    void rejectsUnauthenticatedRequestForEvaluatorLocationEndpoint() throws Exception {
        ResponseEntity<String> response = postJson(
                "/api/riders/" + UUID.randomUUID() + "/location",
                "{\"lat\":17.385,\"lng\":78.486}",
                null);

        assertError(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CUSTOMER", "RESTAURANT", "ADMIN"})
    void rejectsNonRiderRolesForEvaluatorLocationEndpoint(String role) throws Exception {
        String token = signJwt(UUID.randomUUID(), role);

        ResponseEntity<String> response = postJson(
                "/api/riders/" + UUID.randomUUID() + "/location",
                "{\"lat\":17.385,\"lng\":78.486}",
                token);

        assertError(response, HttpStatus.FORBIDDEN, "FORBIDDEN");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"lat\":null,\"lng\":78.486}",
            "{\"lat\":17.385,\"lng\":null}",
            "{\"latitude\":17.385,\"longitude\":78.486}",
            "{\"lat\":-90.01,\"lng\":78.486}",
            "{\"lat\":90.01,\"lng\":78.486}",
            "{\"lat\":17.385,\"lng\":-180.01}",
            "{\"lat\":17.385,\"lng\":180.01}",
            "{\"lat\":\"NaN\",\"lng\":78.486}",
            "{\"lat\":\"Infinity\",\"lng\":78.486}",
            "{\"lat\":17.385,\"lng\":\"-Infinity\"}",
            "{not-json"
    })
    void rejectsInvalidEvaluatorLocationPayloadWithValidationError(String body) throws Exception {
        String token = signJwt(UUID.randomUUID(), "RIDER");

        ResponseEntity<String> response = postJson(
                "/api/riders/" + UUID.randomUUID() + "/location",
                body,
                token);

        assertError(response, HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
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
                .issueTime(Date.from(FIXED_NOW))
                .expirationTime(Date.from(FIXED_NOW.plusSeconds(3600)))
                .build();
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(),
                claims);
        jwt.sign(new MACSigner(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }
}
