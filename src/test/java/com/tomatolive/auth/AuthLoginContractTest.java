package com.tomatolive.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.repository.UserCredentials;
import com.tomatolive.auth.repository.UserRepository;
import com.tomatolive.customer.repository.CustomerRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=" + AuthLoginContractTest.TEST_JWT_SECRET,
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
                "spring.flyway.enabled=false"
        })
@Import(AuthLoginContractTest.FixedClockConfiguration.class)
class AuthLoginContractTest {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final long TEST_JWT_EXPIRATION_SECONDS = 3600L;
    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-22T08:00:00Z");

    @TestConfiguration
    static class FixedClockConfiguration {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);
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

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    private final Map<String, StoredUser> registeredUsers = new ConcurrentHashMap<>();

    @BeforeEach
    void setUpRepositories() {
        registeredUsers.clear();
        reset(userRepository, customerRepository, transactionManager);
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(invocation -> new SimpleTransactionStatus());
        doAnswer(invocation -> {
            UUID id = invocation.getArgument(0);
            String email = invocation.getArgument(1);
            String passwordHash = invocation.getArgument(2);
            String role = invocation.getArgument(3);
            if (registeredUsers.putIfAbsent(email, new StoredUser(id, email, passwordHash, role)) != null) {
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
            StoredUser user = registeredUsers.get(email);
            if (user == null) {
                return Optional.empty();
            }
            return Optional.of(new UserCredentials(
                    user.id(), user.email(), user.passwordHash(), user.role()));
        });
    }

    @Test
    void logsInRegisteredCustomerWithNormalizedEmailAndIssuesValidSignedJwt() throws Exception {
        String rawPassword = "strong-password-123";
        UUID userId = registerCustomer("Alice", "alice.login@example.com", rawPassword);

        ResponseEntity<String> response = postLogin(
                loginPayload("  Alice.Login@Example.COM  ", rawPassword));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        String body = response.getBody();
        assertThat(body)
                .isNotNull()
                .doesNotContain(rawPassword)
                .doesNotContain("passwordHash")
                .doesNotContain("password_hash")
                .doesNotContain(TEST_JWT_SECRET);

        JsonNode json = objectMapper.readTree(body);
        String token = json.get("accessToken").asText();
        assertThat(json.get("tokenType").asText()).isEqualTo("Bearer");
        assertThat(json.get("expiresIn").asLong()).isEqualTo(TEST_JWT_EXPIRATION_SECONDS);

        JsonNode claims = verifyAndDecodeJwt(token, TEST_JWT_SECRET, FIXED_INSTANT);
        assertThat(claims.get("sub").asText()).isEqualTo(userId.toString());
        assertThat(claims.get("role").asText()).isEqualTo("CUSTOMER");
        assertThat(claims.get("iat").asLong()).isEqualTo(FIXED_INSTANT.getEpochSecond());
        assertThat(claims.get("exp").asLong())
                .isEqualTo(FIXED_INSTANT.getEpochSecond() + TEST_JWT_EXPIRATION_SECONDS);
        assertThat(claims.toString())
                .doesNotContain(rawPassword)
                .doesNotContain("passwordHash")
                .doesNotContain("password_hash")
                .doesNotContain(TEST_JWT_SECRET);
    }

    @Test
    void normalizesLoginEmailUsingLocaleRootRegardlessOfDefaultLocale() throws Exception {
        String rawPassword = "strong-password-123";
        UUID userId = registerCustomer("Ipek", "alice.info@example.com", rawPassword);

        Locale originalLocale = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            ResponseEntity<String> response = postLogin(
                    loginPayload("  ALICE.INFO@EXAMPLE.COM  ", rawPassword));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode json = objectMapper.readTree(response.getBody());
            JsonNode claims = verifyAndDecodeJwt(
                    json.get("accessToken").asText(), TEST_JWT_SECRET, FIXED_INSTANT);
            assertThat(claims.get("sub").asText()).isEqualTo(userId.toString());
            assertThat(claims.get("role").asText()).isEqualTo("CUSTOMER");
        } finally {
            Locale.setDefault(originalLocale);
        }
    }

    @Test
    void preservesExactPasswordWhitespaceWithoutTrimmingOrModifying() throws Exception {
        String spacedPassword = "  spaced-pass-123  ";
        registerCustomer("Space User", "space@example.com", spacedPassword);

        ResponseEntity<String> exactResponse = postLogin(
                loginPayload("space@example.com", spacedPassword));
        ResponseEntity<String> trimmedResponse = postLogin(
                loginPayload("space@example.com", spacedPassword.trim()));

        assertThat(exactResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(trimmedResponse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(trimmedResponse.getBody())
                .contains("\"code\":\"INVALID_CREDENTIALS\"")
                .doesNotContain(spacedPassword)
                .doesNotContain(spacedPassword.trim());
    }

    @Test
    void rejectsUnknownEmailAndWrongPasswordWithIdenticalSafeUnauthorizedError() throws Exception {
        String rawPassword = "strong-password-123";
        String wrongPassword = "wrong-password-999";
        registerCustomer("Alice", "alice.auth@example.com", rawPassword);
        clearInvocations(userRepository);

        ResponseEntity<String> unknownEmailResponse = postLogin(
                loginPayload("nobody@example.com", rawPassword));
        ResponseEntity<String> wrongPasswordResponse = postLogin(
                loginPayload("alice.auth@example.com", wrongPassword));

        assertThat(unknownEmailResponse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(wrongPasswordResponse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        JsonNode unknownJson = objectMapper.readTree(unknownEmailResponse.getBody());
        JsonNode wrongJson = objectMapper.readTree(wrongPasswordResponse.getBody());

        assertThat(unknownJson.get("status").asInt()).isEqualTo(401);
        assertThat(unknownJson.get("error").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(unknownJson.get("code").asText()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(unknownJson.get("message").asText()).isEqualTo("Invalid email or password.");
        assertThat(unknownJson.get("path").asText()).isEqualTo("/api/auth/login");
        assertThat(unknownJson.get("details").isEmpty()).isTrue();

        assertThat(wrongJson.get("status")).isEqualTo(unknownJson.get("status"));
        assertThat(wrongJson.get("error")).isEqualTo(unknownJson.get("error"));
        assertThat(wrongJson.get("code")).isEqualTo(unknownJson.get("code"));
        assertThat(wrongJson.get("message")).isEqualTo(unknownJson.get("message"));
        assertThat(wrongJson.get("path")).isEqualTo(unknownJson.get("path"));
        assertThat(wrongJson.get("details")).isEqualTo(unknownJson.get("details"));

        assertThat(unknownEmailResponse.getBody())
                .doesNotContain(rawPassword)
                .doesNotContain("passwordHash")
                .doesNotContain("password_hash")
                .doesNotContain(TEST_JWT_SECRET);
        assertThat(wrongPasswordResponse.getBody())
                .doesNotContain(rawPassword)
                .doesNotContain(wrongPassword)
                .doesNotContain("passwordHash")
                .doesNotContain("password_hash")
                .doesNotContain(TEST_JWT_SECRET);

        assertThat(registeredUsers).containsOnlyKeys("alice.auth@example.com");
        verify(userRepository, never()).insert(
                any(UUID.class),
                anyString(),
                anyString(),
                anyString(),
                any(OffsetDateTime.class));
    }

    @Test
    void derivesRoleFromPersistedUserAndIgnoresClientRoleEscalationAttempt() throws Exception {
        String rawPassword = "strong-password-123";
        UUID userId = registerCustomer("Bob", "bob@example.com", rawPassword);
        String body = """
                {
                  "email": "bob@example.com",
                  "password": "%s",
                  "role": "ADMIN"
                }
                """.formatted(rawPassword);

        ResponseEntity<String> response = postLogin(body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode json = objectMapper.readTree(response.getBody());
        JsonNode claims = verifyAndDecodeJwt(
                json.get("accessToken").asText(), TEST_JWT_SECRET, FIXED_INSTANT);
        assertThat(claims.get("sub").asText()).isEqualTo(userId.toString());
        assertThat(claims.get("role").asText()).isEqualTo("CUSTOMER");
        assertThat(claims.get("role").asText()).isNotEqualTo("ADMIN");
    }

    @Test
    void rejectsExpiredOrTamperedIssuedJwtDuringVerification() throws Exception {
        String rawPassword = "strong-password-123";
        registerCustomer("Token User", "token@example.com", rawPassword);

        ResponseEntity<String> response = postLogin(loginPayload("token@example.com", rawPassword));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        String token = objectMapper.readTree(response.getBody()).get("accessToken").asText();
        String[] parts = token.split("\\.");
        assertThat(parts).hasSize(3);

        assertThatThrownBy(() -> verifyAndDecodeJwt(
                token, TEST_JWT_SECRET, FIXED_INSTANT.plusSeconds(TEST_JWT_EXPIRATION_SECONDS)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("expired");

        String tamperedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)
                        .replace("CUSTOMER", "ADMIN")
                        .getBytes(StandardCharsets.UTF_8));
        String payloadTamperedToken = parts[0] + "." + tamperedPayload + "." + parts[2];
        assertThatThrownBy(() -> verifyAndDecodeJwt(payloadTamperedToken, TEST_JWT_SECRET, FIXED_INSTANT))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("signature");

        byte[] signatureBytes = Base64.getUrlDecoder().decode(parts[2]);
        signatureBytes[0] ^= 0x01;
        String tamperedSignature = Base64.getUrlEncoder().withoutPadding().encodeToString(signatureBytes);
        String signatureTamperedToken = parts[0] + "." + parts[1] + "." + tamperedSignature;
        assertThatThrownBy(() -> verifyAndDecodeJwt(signatureTamperedToken, TEST_JWT_SECRET, FIXED_INSTANT))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("signature");

        assertThatThrownBy(() -> verifyAndDecodeJwt(
                token, "different-secret-value-at-least-32-bytes-long", FIXED_INSTANT))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("signature");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "ééééééééééééééééééééééééééééééééééééé",
            "🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑"
    })
    void rejectsOversizedPasswordsWithUnauthorizedWithoutInvokingPasswordEncoder(String oversizedPassword)
            throws Exception {
        assertThat(oversizedPassword.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(72);
        String validPassword = "strong-password-123";
        registerCustomer("Oversized User", "oversized@example.com", validPassword);
        clearInvocations(passwordEncoder);

        ResponseEntity<String> response = postLogin(loginPayload("oversized@example.com", oversizedPassword));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("status").asInt()).isEqualTo(401);
        assertThat(json.get("error").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(json.get("code").asText()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(json.get("message").asText()).isEqualTo("Invalid email or password.");
        assertThat(json.get("path").asText()).isEqualTo("/api/auth/login");
        assertThat(json.get("details").isEmpty()).isTrue();
        assertThat(response.getBody())
                .doesNotContain(oversizedPassword)
                .doesNotContain(validPassword)
                .doesNotContain("passwordHash")
                .doesNotContain("password_hash")
                .doesNotContain(TEST_JWT_SECRET);

        verify(passwordEncoder, never()).matches(anyString(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "not-an-email", "alice@"})
    void rejectsBlankAndInvalidEmailsWithStandardizedValidationError(String email) {
        String rawPassword = "strong-password-123";

        ResponseEntity<String> response = postLogin(loginPayload(email, rawPassword));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody())
                .contains("\"status\":400")
                .contains("\"error\":\"BAD_REQUEST\"")
                .contains("\"code\":\"VALIDATION_ERROR\"")
                .contains("\"path\":\"/api/auth/login\"")
                .contains("email:")
                .doesNotContain(rawPassword)
                .doesNotContain(TEST_JWT_SECRET);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void rejectsBlankPasswordWithStandardizedValidationError(String password) {
        ResponseEntity<String> response = postLogin(loginPayload("alice@example.com", password));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody())
                .contains("\"status\":400")
                .contains("\"error\":\"BAD_REQUEST\"")
                .contains("\"code\":\"VALIDATION_ERROR\"")
                .contains("\"path\":\"/api/auth/login\"")
                .contains("password:")
                .doesNotContain(TEST_JWT_SECRET);
    }

    private UUID registerCustomer(String name, String email, String password) throws Exception {
        String body = """
                {
                  "name": "%s",
                  "email": "%s",
                  "password": "%s"
                }
                """.formatted(name, email, password);
        ResponseEntity<String> response = postJson("/api/auth/register", body);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(objectMapper.readTree(response.getBody()).get("userId").asText());
    }

    private String loginPayload(String email, String password) {
        return """
                {
                  "email": "%s",
                  "password": "%s"
                }
                """.formatted(email, password);
    }

    private ResponseEntity<String> postLogin(String jsonBody) {
        return postJson("/api/auth/login", jsonBody);
    }

    private ResponseEntity<String> postJson(String path, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity(path, new HttpEntity<>(jsonBody, headers), String.class);
    }

    private JsonNode verifyAndDecodeJwt(String token, String secret, Instant evaluationTime)
            throws Exception {
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            throw new SecurityException("Invalid JWT structure.");
        }
        String signedContent = parts[0] + "." + parts[1];
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] expectedSignature = mac.doFinal(signedContent.getBytes(StandardCharsets.US_ASCII));
        byte[] actualSignature = Base64.getUrlDecoder().decode(parts[2]);
        if (!MessageDigest.isEqual(expectedSignature, actualSignature)) {
            throw new SecurityException("Invalid JWT signature.");
        }
        JsonNode header = objectMapper.readTree(Base64.getUrlDecoder().decode(parts[0]));
        if (!"HS256".equals(header.path("alg").asText())) {
            throw new SecurityException("Unsupported JWT algorithm.");
        }
        JsonNode payload = objectMapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
        long exp = payload.path("exp").asLong(Long.MIN_VALUE);
        if (evaluationTime.getEpochSecond() >= exp) {
            throw new SecurityException("JWT is expired.");
        }
        return payload;
    }

    private record StoredUser(UUID id, String email, String passwordHash, String role) {
    }
}
