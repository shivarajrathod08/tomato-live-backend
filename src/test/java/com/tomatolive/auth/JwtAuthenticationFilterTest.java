package com.tomatolive.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.PlainHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.tomatolive.auth.repository.UserCredentials;
import com.tomatolive.auth.repository.UserRepository;
import com.tomatolive.customer.repository.CustomerRepository;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=" + JwtAuthenticationFilterTest.TEST_JWT_SECRET,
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
@Import({
        JwtAuthenticationFilterTest.FixedClockConfiguration.class,
        JwtAuthenticationFilterTest.ProtectedTestEndpointController.class
})
class JwtAuthenticationFilterTest {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final String WRONG_JWT_SECRET = "wrong-test-jwt-secret-value-at-least-32-bytes";
    private static final String PROTECTED_ENDPOINT = "/api/test/protected/me";
    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-22T12:00:00Z");

    @TestConfiguration
    static class FixedClockConfiguration {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);
        }
    }

    @RestController
    static class ProtectedTestEndpointController {

        @GetMapping(PROTECTED_ENDPOINT)
        ResponseEntity<Map<String, Object>> currentUser(HttpServletRequest request) {
            Principal principal = request.getUserPrincipal();
            if (principal == null) {
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .body(Map.of("error", "NO_PRINCIPAL"));
            }
            String role = Stream.of("CUSTOMER", "RESTAURANT", "RIDER", "ADMIN")
                    .filter(request::isUserInRole)
                    .findFirst()
                    .orElse("");
            return ResponseEntity.ok(Map.of(
                    "userId", principal.getName(),
                    "role", role));
        }
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private CustomerRepository customerRepository;

    @MockitoBean
    private PlatformTransactionManager transactionManager;

    private final Map<String, UserCredentials> registeredUsers = new ConcurrentHashMap<>();

    @BeforeEach
    void setUpRepositories() {
        registeredUsers.clear();
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(invocation -> new SimpleTransactionStatus());
        doAnswer(invocation -> {
            UUID id = invocation.getArgument(0);
            String email = invocation.getArgument(1);
            String passwordHash = invocation.getArgument(2);
            String role = invocation.getArgument(3);
            if (registeredUsers.putIfAbsent(email, new UserCredentials(id, email, passwordHash, role)) != null) {
                throw new DuplicateKeyException(
                        "duplicate key",
                        new PSQLException(
                                "ERROR: duplicate key value violates unique constraint \"uq_users_email_lower\"",
                                PSQLState.UNIQUE_VIOLATION));
            }
            return null;
        }).when(userRepository).insert(
                any(UUID.class),
                anyString(),
                anyString(),
                anyString(),
                any(OffsetDateTime.class));
        when(userRepository.findByEmail(anyString())).thenAnswer(invocation -> {
            String email = invocation.getArgument(0);
            return Optional.ofNullable(registeredUsers.get(email));
        });
    }

    @Test
    void authenticatesProtectedEndpointWithValidSignedJwt() throws Exception {
        UUID userId = UUID.randomUUID();
        String token = signJwt(
                JWSAlgorithm.HS256,
                TEST_JWT_SECRET,
                userId.toString(),
                "CUSTOMER",
                FIXED_INSTANT.minusSeconds(60),
                FIXED_INSTANT.plusSeconds(3540));

        ResponseEntity<String> response = getProtected("Bearer " + token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("userId").asText()).isEqualTo(userId.toString());
        assertThat(json.get("role").asText()).isEqualTo("CUSTOMER");
    }

    @Test
    void ignoresSpoofedRoleAndUserHeadersWhenAuthenticatingValidJwt() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID forgedUserId = UUID.randomUUID();
        String token = signJwt(
                JWSAlgorithm.HS256,
                TEST_JWT_SECRET,
                userId.toString(),
                "CUSTOMER",
                FIXED_INSTANT.minusSeconds(10),
                FIXED_INSTANT.plusSeconds(3590));

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.set("X-Role", "ADMIN");
        headers.set("X-User-Id", forgedUserId.toString());

        ResponseEntity<String> response = restTemplate.exchange(
                PROTECTED_ENDPOINT,
                HttpMethod.GET,
                new HttpEntity<>(headers),
                String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("userId").asText()).isEqualTo(userId.toString());
        assertThat(json.get("role").asText()).isEqualTo("CUSTOMER");
    }

    @Test
    void rejectsMissingAuthorizationHeaderOnProtectedEndpoint() throws Exception {
        ResponseEntity<String> response = restTemplate.getForEntity(PROTECTED_ENDPOINT, String.class);

        assertUnauthorizedError(response, null);
    }

    @Test
    void rejectsJwtSignedWithWrongSecret() throws Exception {
        String token = signJwt(
                JWSAlgorithm.HS256,
                WRONG_JWT_SECRET,
                UUID.randomUUID().toString(),
                "CUSTOMER",
                FIXED_INSTANT.minusSeconds(10),
                FIXED_INSTANT.plusSeconds(3590));

        ResponseEntity<String> response = getProtected("Bearer " + token);

        assertUnauthorizedError(response, token);
    }

    @Test
    void rejectsJwtWithTamperedPayload() throws Exception {
        String token = signJwt(
                JWSAlgorithm.HS256,
                TEST_JWT_SECRET,
                UUID.randomUUID().toString(),
                "CUSTOMER",
                FIXED_INSTANT.minusSeconds(10),
                FIXED_INSTANT.plusSeconds(3590));
        String[] parts = token.split("\\.");
        String tamperedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)
                        .replace("CUSTOMER", "ADMIN")
                        .getBytes(StandardCharsets.UTF_8));
        String tamperedToken = parts[0] + "." + tamperedPayload + "." + parts[2];

        ResponseEntity<String> response = getProtected("Bearer " + tamperedToken);

        assertUnauthorizedError(response, tamperedToken);
    }

    @Test
    void rejectsExpiredJwtAndJwtAtExactExpirationBoundary() throws Exception {
        String expiredToken = signJwt(
                JWSAlgorithm.HS256,
                TEST_JWT_SECRET,
                UUID.randomUUID().toString(),
                "CUSTOMER",
                FIXED_INSTANT.minusSeconds(3601),
                FIXED_INSTANT.minusSeconds(1));
        String exactBoundaryToken = signJwt(
                JWSAlgorithm.HS256,
                TEST_JWT_SECRET,
                UUID.randomUUID().toString(),
                "CUSTOMER",
                FIXED_INSTANT.minusSeconds(3600),
                FIXED_INSTANT);

        assertUnauthorizedError(getProtected("Bearer " + expiredToken), expiredToken);
        assertUnauthorizedError(getProtected("Bearer " + exactBoundaryToken), exactBoundaryToken);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "Basic dXNlcjpwYXNz",
            "Bearer",
            "Bearer   ",
            "Bearer not-a-jwt",
            "Bearer a.b.c"
    })
    void rejectsMalformedAuthorizationHeaders(String headerValue) throws Exception {
        ResponseEntity<String> response = getProtected(headerValue);

        assertUnauthorizedError(response, headerValue.length() > 10 ? headerValue : null);
    }

    @Test
    void rejectsBearerHeaderWithTrailingGarbageAfterValidToken() throws Exception {
        String token = signJwt(
                JWSAlgorithm.HS256,
                TEST_JWT_SECRET,
                UUID.randomUUID().toString(),
                "CUSTOMER",
                FIXED_INSTANT.minusSeconds(10),
                FIXED_INSTANT.plusSeconds(3590));

        ResponseEntity<String> response = getProtected("Bearer " + token + " extra");

        assertUnauthorizedError(response, token);
    }

    @Test
    void rejectsUnsignedNoneAlgorithmJwt() throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(UUID.randomUUID().toString())
                .claim("role", "ADMIN")
                .issueTime(Date.from(FIXED_INSTANT.minusSeconds(10)))
                .expirationTime(Date.from(FIXED_INSTANT.plusSeconds(3590)))
                .build();
        String unsignedToken = new PlainJWT(new PlainHeader.Builder().type(JOSEObjectType.JWT).build(), claims)
                .serialize();

        ResponseEntity<String> response = getProtected("Bearer " + unsignedToken);

        assertUnauthorizedError(response, unsignedToken);
    }

    @Test
    void rejectsUnsupportedHs384AndHs512SignedJwts() throws Exception {
        String hs384Secret = "hs384-secret-value-with-at-least-forty-eight-bytes-padding";
        String hs512Secret = "hs512-secret-value-with-at-least-sixty-four-bytes-of-test-padding-data";
        String hs384Token = signJwt(
                JWSAlgorithm.HS384,
                hs384Secret,
                UUID.randomUUID().toString(),
                "CUSTOMER",
                FIXED_INSTANT.minusSeconds(10),
                FIXED_INSTANT.plusSeconds(3590));
        String hs512Token = signJwt(
                JWSAlgorithm.HS512,
                hs512Secret,
                UUID.randomUUID().toString(),
                "CUSTOMER",
                FIXED_INSTANT.minusSeconds(10),
                FIXED_INSTANT.plusSeconds(3590));

        assertUnauthorizedError(getProtected("Bearer " + hs384Token), hs384Token);
        assertUnauthorizedError(getProtected("Bearer " + hs512Token), hs512Token);
    }

    @Test
    void rejectsJwtWithNonUuidSubjectOrMissingRole() throws Exception {
        String nonUuidSubToken = signJwt(
                JWSAlgorithm.HS256,
                TEST_JWT_SECRET,
                "not-a-uuid",
                "CUSTOMER",
                FIXED_INSTANT.minusSeconds(10),
                FIXED_INSTANT.plusSeconds(3590));
        String missingRoleToken = signJwt(
                JWSAlgorithm.HS256,
                TEST_JWT_SECRET,
                UUID.randomUUID().toString(),
                null,
                FIXED_INSTANT.minusSeconds(10),
                FIXED_INSTANT.plusSeconds(3590));

        assertUnauthorizedError(getProtected("Bearer " + nonUuidSubToken), nonUuidSubToken);
        assertUnauthorizedError(getProtected("Bearer " + missingRoleToken), missingRoleToken);
    }

    @Test
    void keepsPublicRegistrationAndLoginEndpointsAccessibleWithoutToken() throws Exception {
        String rawPassword = "strong-password-123";
        ResponseEntity<String> registerResponse = postJson(
                "/api/auth/register",
                """
                        {
                          "name": "Public User",
                          "email": "public@example.com",
                          "password": "%s"
                        }
                        """.formatted(rawPassword));
        assertThat(registerResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<String> loginResponse = postJson(
                "/api/auth/login",
                """
                        {
                          "email": "public@example.com",
                          "password": "%s"
                        }
                        """.formatted(rawPassword));
        assertThat(loginResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(objectMapper.readTree(loginResponse.getBody()).get("accessToken").asText()).isNotBlank();
    }

    @Test
    void keepsActuatorHealthAccessibleWithoutToken() {
        ResponseEntity<String> response = restTemplate.getForEntity("/actuator/health", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"status\":\"UP\"");
    }

    @Test
    void doesNotLeakAuthenticationContextBetweenRequests() throws Exception {
        UUID aliceId = UUID.randomUUID();
        UUID bobId = UUID.randomUUID();
        String aliceToken = signJwt(
                JWSAlgorithm.HS256,
                TEST_JWT_SECRET,
                aliceId.toString(),
                "CUSTOMER",
                FIXED_INSTANT.minusSeconds(10),
                FIXED_INSTANT.plusSeconds(3590));
        String bobToken = signJwt(
                JWSAlgorithm.HS256,
                TEST_JWT_SECRET,
                bobId.toString(),
                "RIDER",
                FIXED_INSTANT.minusSeconds(10),
                FIXED_INSTANT.plusSeconds(3590));

        ResponseEntity<String> aliceResponse = getProtected("Bearer " + aliceToken);
        assertThat(aliceResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(objectMapper.readTree(aliceResponse.getBody()).get("userId").asText())
                .isEqualTo(aliceId.toString());

        assertUnauthorizedError(restTemplate.getForEntity(PROTECTED_ENDPOINT, String.class), null);
        assertUnauthorizedError(getProtected("Bearer invalid.jwt.token"), "invalid.jwt.token");

        ResponseEntity<String> bobResponse = getProtected("Bearer " + bobToken);
        assertThat(bobResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode bobJson = objectMapper.readTree(bobResponse.getBody());
        assertThat(bobJson.get("userId").asText()).isEqualTo(bobId.toString());
        assertThat(bobJson.get("role").asText()).isEqualTo("RIDER");
    }

    private ResponseEntity<String> getProtected(String authorizationHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.AUTHORIZATION, authorizationHeader);
        return restTemplate.exchange(
                PROTECTED_ENDPOINT,
                HttpMethod.GET,
                new HttpEntity<>(headers),
                String.class);
    }

    private ResponseEntity<String> postJson(String path, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity(path, new HttpEntity<>(jsonBody, headers), String.class);
    }

    private void assertUnauthorizedError(ResponseEntity<String> response, String sensitiveToken)
            throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getHeaders().getContentType()).isNotNull();
        assertThat(response.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        String body = response.getBody();
        assertThat(body)
                .isNotNull()
                .doesNotContain(TEST_JWT_SECRET)
                .doesNotContain(WRONG_JWT_SECRET);
        if (sensitiveToken != null && !sensitiveToken.isBlank()) {
            assertThat(body).doesNotContain(sensitiveToken);
        }
        JsonNode json = objectMapper.readTree(body);
        assertThat(json.get("status").asInt()).isEqualTo(401);
        assertThat(json.get("error").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(json.get("code").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(json.get("path").asText()).isEqualTo(PROTECTED_ENDPOINT);
        assertThat(json.get("details").isEmpty()).isTrue();
    }

    private String signJwt(
            JWSAlgorithm algorithm,
            String secret,
            String subject,
            String role,
            Instant issuedAt,
            Instant expiresAt) throws Exception {
        JWTClaimsSet.Builder claimsBuilder = new JWTClaimsSet.Builder()
                .subject(subject)
                .issueTime(Date.from(issuedAt))
                .expirationTime(Date.from(expiresAt));
        if (role != null) {
            claimsBuilder.claim("role", role);
        }
        JWSHeader header = new JWSHeader.Builder(algorithm)
                .type(JOSEObjectType.JWT)
                .build();
        SignedJWT signedJwt = new SignedJWT(header, claimsBuilder.build());
        signedJwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
        return signedJwt.serialize();
    }
}
