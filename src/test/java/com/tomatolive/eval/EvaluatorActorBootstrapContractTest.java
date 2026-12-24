package com.tomatolive.eval;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=" + EvaluatorActorBootstrapContractTest.TEST_JWT_SECRET,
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
@Import(EvaluatorActorBootstrapContractTest.FixedClockConfiguration.class)
class EvaluatorActorBootstrapContractTest {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T18:00:00Z");
    private static final String BOOTSTRAP_BODY = """
            {"riders":2,"restaurants":1,"customers":1,"near":{"lat":17.385,"lng":78.4867},"rider_capacity":2}
            """;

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

    @Test
    void rejectsBootstrapEndpointWhenDisabledByDefault() throws Exception {
        ResponseEntity<String> unauthenticated = postBootstrap(BOOTSTRAP_BODY, null);
        assertThat(unauthenticated.getStatusCode().value()).isIn(401, 404);

        String adminToken = signJwt(UUID.randomUUID(), "ADMIN");
        ResponseEntity<String> authenticated = postBootstrap(BOOTSTRAP_BODY, adminToken);
        assertThat(authenticated.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(authenticated.getBody()).doesNotContain("\"riders\"");
    }

    private ResponseEntity<String> postBootstrap(String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.setBearerAuth(bearerToken);
        }
        return restTemplate.exchange(
                "/api/eval/actors", HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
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
