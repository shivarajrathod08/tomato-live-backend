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
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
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
import java.util.Date;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=" + RoleBasedAuthorizationTest.TEST_JWT_SECRET,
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
        RoleBasedAuthorizationTest.FixedClockConfiguration.class,
        RoleBasedAuthorizationTest.RoleProtectedTestController.class
})
class RoleBasedAuthorizationTest {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final String WRONG_JWT_SECRET = "wrong-test-jwt-secret-value-at-least-32-bytes";
    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-22T12:00:00Z");

    private static final String CUSTOMER_PATH = "/api/test/rbac/customer";
    private static final String RESTAURANT_PATH = "/api/test/rbac/restaurant";
    private static final String RIDER_PATH = "/api/test/rbac/rider";
    private static final String ADMIN_PATH = "/api/test/rbac/admin";

    @TestConfiguration
    static class FixedClockConfiguration {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);
        }
    }

    @RestController
    static class RoleProtectedTestController {

        @GetMapping(CUSTOMER_PATH)
        @PreAuthorize("hasRole('CUSTOMER')")
        Map<String, Object> customerOnly(HttpServletRequest request) {
            return principalBody(request);
        }

        @GetMapping(RESTAURANT_PATH)
        @PreAuthorize("hasRole('RESTAURANT')")
        Map<String, Object> restaurantOnly(HttpServletRequest request) {
            return principalBody(request);
        }

        @GetMapping(RIDER_PATH)
        @PreAuthorize("hasRole('RIDER')")
        Map<String, Object> riderOnly(HttpServletRequest request) {
            return principalBody(request);
        }

        @GetMapping(ADMIN_PATH)
        @PreAuthorize("hasRole('ADMIN')")
        Map<String, Object> adminOnly(HttpServletRequest request) {
            return principalBody(request);
        }

        private Map<String, Object> principalBody(HttpServletRequest request) {
            Principal principal = request.getUserPrincipal();
            String role = Stream.of("CUSTOMER", "RESTAURANT", "RIDER", "ADMIN")
                    .filter(request::isUserInRole)
                    .findFirst()
                    .orElse("");
            return Map.of(
                    "userId", principal == null ? "" : principal.getName(),
                    "role", role);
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
    void allowsCustomerToAccessCustomerEndpoint() throws Exception {
        assertAuthorized(CUSTOMER_PATH, "CUSTOMER");
    }

    @Test
    void allowsRestaurantToAccessRestaurantEndpoint() throws Exception {
        assertAuthorized(RESTAURANT_PATH, "RESTAURANT");
    }

    @Test
    void allowsRiderToAccessRiderEndpoint() throws Exception {
        assertAuthorized(RIDER_PATH, "RIDER");
    }

    @Test
    void allowsAdminToAccessAdminEndpoint() throws Exception {
        assertAuthorized(ADMIN_PATH, "ADMIN");
    }

    @Test
    void forbidsCustomerFromRestaurantEndpoint() throws Exception {
        assertForbidden(RESTAURANT_PATH, "CUSTOMER");
    }

    @Test
    void forbidsCustomerFromRiderEndpoint() throws Exception {
        assertForbidden(RIDER_PATH, "CUSTOMER");
    }

    @Test
    void forbidsCustomerFromAdminEndpoint() throws Exception {
        assertForbidden(ADMIN_PATH, "CUSTOMER");
    }

    @Test
    void forbidsRestaurantFromCustomerEndpoint() throws Exception {
        assertForbidden(CUSTOMER_PATH, "RESTAURANT");
    }

    @Test
    void forbidsRestaurantFromRiderEndpoint() throws Exception {
        assertForbidden(RIDER_PATH, "RESTAURANT");
    }

    @Test
    void forbidsRiderFromAdminEndpoint() throws Exception {
        assertForbidden(ADMIN_PATH, "RIDER");
    }

    @Test
    void rejectsMissingAuthenticationWithStandardizedUnauthorized() throws Exception {
        ResponseEntity<String> response = restTemplate.getForEntity(CUSTOMER_PATH, String.class);

        assertStandardError(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", CUSTOMER_PATH, null);
    }

    @Test
    void rejectsInvalidSignatureAndUnsupportedRoleClaimWithUnauthorized() throws Exception {
        String wrongSecretToken = signJwt(WRONG_JWT_SECRET, UUID.randomUUID().toString(), "ADMIN");
        String unsupportedRoleToken = signJwt(TEST_JWT_SECRET, UUID.randomUUID().toString(), "SUPERADMIN");

        assertStandardError(
                getWithToken(ADMIN_PATH, wrongSecretToken),
                HttpStatus.UNAUTHORIZED,
                "UNAUTHORIZED",
                ADMIN_PATH,
                wrongSecretToken);
        assertStandardError(
                getWithToken(ADMIN_PATH, unsupportedRoleToken),
                HttpStatus.UNAUTHORIZED,
                "UNAUTHORIZED",
                ADMIN_PATH,
                unsupportedRoleToken);
    }

    @Test
    void ignoresSpoofedRoleAndUserHeadersOnRoleProtectedEndpoints() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID forgedUserId = UUID.randomUUID();
        String customerToken = signJwt(TEST_JWT_SECRET, userId.toString(), "CUSTOMER");

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(customerToken);
        headers.set("X-Role", "ADMIN");
        headers.set("X-User-Id", forgedUserId.toString());

        ResponseEntity<String> adminResponse = restTemplate.exchange(
                ADMIN_PATH,
                HttpMethod.GET,
                new HttpEntity<>(headers),
                String.class);
        assertStandardError(adminResponse, HttpStatus.FORBIDDEN, "FORBIDDEN", ADMIN_PATH, customerToken);

        ResponseEntity<String> customerResponse = restTemplate.exchange(
                CUSTOMER_PATH,
                HttpMethod.GET,
                new HttpEntity<>(headers),
                String.class);
        assertThat(customerResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode json = objectMapper.readTree(customerResponse.getBody());
        assertThat(json.get("userId").asText()).isEqualTo(userId.toString());
        assertThat(json.get("role").asText()).isEqualTo("CUSTOMER");
    }

    @Test
    void keepsPublicRegistrationLoginAndHealthEndpointsAccessible() throws Exception {
        String rawPassword = "strong-password-123";
        ResponseEntity<String> registerResponse = postJson(
                "/api/auth/register",
                """
                        {
                          "name": "RBAC Public",
                          "email": "rbac.public@example.com",
                          "password": "%s"
                        }
                        """.formatted(rawPassword));
        assertThat(registerResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<String> loginResponse = postJson(
                "/api/auth/login",
                """
                        {
                          "email": "rbac.public@example.com",
                          "password": "%s"
                        }
                        """.formatted(rawPassword));
        assertThat(loginResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(objectMapper.readTree(loginResponse.getBody()).get("accessToken").asText()).isNotBlank();

        ResponseEntity<String> healthResponse = restTemplate.getForEntity("/actuator/health", String.class);
        assertThat(healthResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(healthResponse.getBody()).contains("\"status\":\"UP\"");
    }

    private void assertAuthorized(String path, String role) throws Exception {
        UUID userId = UUID.randomUUID();
        String token = signJwt(TEST_JWT_SECRET, userId.toString(), role);

        ResponseEntity<String> response = getWithToken(path, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("userId").asText()).isEqualTo(userId.toString());
        assertThat(json.get("role").asText()).isEqualTo(role);
    }

    private void assertForbidden(String path, String role) throws Exception {
        String token = signJwt(TEST_JWT_SECRET, UUID.randomUUID().toString(), role);

        ResponseEntity<String> response = getWithToken(path, token);

        assertStandardError(response, HttpStatus.FORBIDDEN, "FORBIDDEN", path, token);
    }

    private void assertStandardError(
            ResponseEntity<String> response,
            HttpStatus expectedStatus,
            String expectedCode,
            String expectedPath,
            String sensitiveToken) throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(expectedStatus);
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
        assertThat(json.get("status").asInt()).isEqualTo(expectedStatus.value());
        assertThat(json.get("error").asText()).isEqualTo(expectedStatus.name());
        assertThat(json.get("code").asText()).isEqualTo(expectedCode);
        assertThat(json.get("path").asText()).isEqualTo(expectedPath);
        assertThat(json.get("details").isEmpty()).isTrue();
    }

    private ResponseEntity<String> getWithToken(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private ResponseEntity<String> postJson(String path, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity(path, new HttpEntity<>(jsonBody, headers), String.class);
    }

    private String signJwt(String secret, String subject, String role) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(subject)
                .claim("role", role)
                .issueTime(Date.from(FIXED_INSTANT.minusSeconds(10)))
                .expirationTime(Date.from(FIXED_INSTANT.plusSeconds(3590)))
                .build();
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.HS256)
                .type(JOSEObjectType.JWT)
                .build();
        SignedJWT signedJwt = new SignedJWT(header, claims);
        signedJwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
        return signedJwt.serialize();
    }
}
