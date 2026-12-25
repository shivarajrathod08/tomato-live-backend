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
                "tomato.security.jwt-secret=" + SupportControllerContractTest.TEST_JWT_SECRET,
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
@Import(SupportControllerContractTest.FixedClockConfiguration.class)
class SupportControllerContractTest {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-25T10:00:00Z");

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
    void rejectsUnauthenticatedSupportRequest() throws Exception {
        ResponseEntity<String> response = postAsk(
                "{\"orderId\":\"" + UUID.randomUUID() + "\",\"question\":\"Where is my order?\"}",
                null);
        assertError(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESTAURANT", "RIDER", "ADMIN"})
    void rejectsNonCustomerRolesOnSupportEndpoint(String role) throws Exception {
        ResponseEntity<String> response = postAsk(
                "{\"orderId\":\"" + UUID.randomUUID() + "\",\"question\":\"Where is my order?\"}",
                signJwt(UUID.randomUUID(), role));
        assertError(response, HttpStatus.FORBIDDEN, "FORBIDDEN");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"question\":\"Where is my order?\"}",
            "{\"orderId\":\"not-a-uuid\",\"question\":\"Where is my order?\"}",
            "{\"orderId\":\"11111111-1111-1111-1111-111111111111\",\"question\":\"   \"}",
            "{\"orderId\":\"11111111-1111-1111-1111-111111111111\"}",
            "{invalid-json"
    })
    void rejectsInvalidSupportRequestPayloadsWithValidationError(String body) throws Exception {
        ResponseEntity<String> response = postAsk(body, signJwt(UUID.randomUUID(), "CUSTOMER"));
        assertError(response, HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
    }

    @Test
    void rejectsOversizedQuestionWithValidationError() throws Exception {
        String longQuestion = "a".repeat(501);
        ResponseEntity<String> response = postAsk(
                "{\"orderId\":\"" + UUID.randomUUID() + "\",\"question\":\"" + longQuestion + "\"}",
                signJwt(UUID.randomUUID(), "CUSTOMER"));
        assertError(response, HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
    }

    private ResponseEntity<String> postAsk(String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.setBearerAuth(bearerToken);
        }
        return restTemplate.exchange(
                "/api/support/ask",
                HttpMethod.POST,
                new HttpEntity<>(body, headers),
                String.class);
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
