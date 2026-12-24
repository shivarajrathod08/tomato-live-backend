package com.tomatolive.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.repository.UserCredentials;
import com.tomatolive.auth.repository.UserRepository;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("postgres")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=" + AuthLoginPostgresIT.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "spring.flyway.enabled=true"
        })
@Import(AuthLoginPostgresIT.FixedClockConfiguration.class)
class AuthLoginPostgresIT {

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
    private TransactionTemplate transactionTemplate;

    @Autowired
    private UserRepository userRepository;

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    @BeforeEach
    @AfterEach
    void cleanIdentityTables() {
        jdbcTemplate.execute("DELETE FROM customers");
        jdbcTemplate.execute("DELETE FROM users");
        clearInvocations(passwordEncoder);
    }

    @Test
    void logsInPersistedCustomerAndIssuesValidMinimalSignedJwt() throws Exception {
        String email = "alice.login@example.com";
        String rawPassword = "strong-password-123";
        UUID userId = registerCustomer("Alice", email, rawPassword);
        String storedHash = jdbcTemplate.queryForObject(
                "SELECT password_hash FROM users WHERE id = ?",
                String.class,
                userId);

        ResponseEntity<String> response = postLogin(loginPayload(email, rawPassword));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        String body = response.getBody();
        assertThat(body)
                .isNotNull()
                .doesNotContain(rawPassword)
                .doesNotContain(storedHash)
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
        assertThat(claims.has("email")).isFalse();
        assertThat(claims.toString())
                .doesNotContain(rawPassword)
                .doesNotContain(storedHash)
                .doesNotContain(email)
                .doesNotContain(TEST_JWT_SECRET);
    }

    @Test
    void authenticatesWithWhitespacePaddedUppercaseEmailUnderLocaleRoot() throws Exception {
        String rawPassword = "strong-password-123";
        UUID userId = registerCustomer("Alice Norm", "alice.norm@example.com", rawPassword);

        Locale originalLocale = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            ResponseEntity<String> response = postLogin(
                    loginPayload("  ALICE.NORM@EXAMPLE.COM  ", rawPassword));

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
    void rejectsUnknownEmailAndWrongPasswordWithIdenticalErrorWithoutMutatingDatabase()
            throws Exception {
        String email = "alice.fail@example.com";
        String rawPassword = "strong-password-123";
        String wrongPassword = "wrong-password-999";
        UUID userId = registerCustomer("Alice Fail", email, rawPassword);
        String originalHash = jdbcTemplate.queryForObject(
                "SELECT password_hash FROM users WHERE id = ?",
                String.class,
                userId);

        ResponseEntity<String> unknownResponse = postLogin(
                loginPayload("nobody@example.com", rawPassword));
        ResponseEntity<String> wrongPasswordResponse = postLogin(
                loginPayload(email, wrongPassword));

        assertThat(unknownResponse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(wrongPasswordResponse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        JsonNode unknownJson = objectMapper.readTree(unknownResponse.getBody());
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

        assertThat(unknownResponse.getBody())
                .doesNotContain(rawPassword)
                .doesNotContain(originalHash)
                .doesNotContain(TEST_JWT_SECRET);
        assertThat(wrongPasswordResponse.getBody())
                .doesNotContain(rawPassword)
                .doesNotContain(wrongPassword)
                .doesNotContain(originalHash)
                .doesNotContain(TEST_JWT_SECRET);

        assertThat(countRows("users")).isEqualTo(1);
        assertThat(countRows("customers")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT password_hash FROM users WHERE id = ?",
                String.class,
                userId)).isEqualTo(originalHash);
    }

    @Test
    void enforcesPasswordByteLimitAndExactWhitespaceAgainstRealDatabase() throws Exception {
        String email = "space.user@example.com";
        String spacedPassword = "  spaced-pass-123  ";
        registerCustomer("Space User", email, spacedPassword);

        ResponseEntity<String> exactResponse = postLogin(loginPayload(email, spacedPassword));
        ResponseEntity<String> trimmedResponse = postLogin(loginPayload(email, spacedPassword.trim()));

        assertThat(exactResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(trimmedResponse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(trimmedResponse.getBody()).contains("\"code\":\"INVALID_CREDENTIALS\"");

        clearInvocations(passwordEncoder);
        String oversizedAscii = "a".repeat(73);
        String oversizedUtf8 = "🔑".repeat(19);
        assertThat(oversizedUtf8.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(72);

        ResponseEntity<String> asciiResponse = postLogin(loginPayload(email, oversizedAscii));
        ResponseEntity<String> utf8Response = postLogin(loginPayload(email, oversizedUtf8));

        assertThat(asciiResponse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(utf8Response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(asciiResponse.getBody())
                .contains("\"code\":\"INVALID_CREDENTIALS\"")
                .doesNotContain(oversizedAscii)
                .doesNotContain(TEST_JWT_SECRET);
        assertThat(utf8Response.getBody())
                .contains("\"code\":\"INVALID_CREDENTIALS\"")
                .doesNotContain(oversizedUtf8)
                .doesNotContain(TEST_JWT_SECRET);
        verify(passwordEncoder, never()).matches(anyString(), anyString());
    }

    @Test
    void verifiesUnknownEmailsAgainstFixedDummyBcryptHash() {
        clearInvocations(passwordEncoder);

        ResponseEntity<String> first = postLogin(loginPayload("unknown1@example.com", "candidate-pass-1"));
        ResponseEntity<String> second = postLogin(loginPayload("unknown2@example.com", "candidate-pass-1"));

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(first.getBody()).contains("\"code\":\"INVALID_CREDENTIALS\"");
        assertThat(second.getBody()).contains("\"code\":\"INVALID_CREDENTIALS\"");

        ArgumentCaptor<String> hashCaptor = ArgumentCaptor.forClass(String.class);
        verify(passwordEncoder, times(2)).matches(anyString(), hashCaptor.capture());
        verify(passwordEncoder, never()).encode(anyString());

        List<String> usedHashes = hashCaptor.getAllValues();
        assertThat(usedHashes).hasSize(2);
        assertThat(usedHashes.get(0))
                .startsWith("$2a$10$")
                .hasSize(60)
                .isEqualTo(usedHashes.get(1));
        assertThat(countRows("users")).isZero();
        assertThat(countRows("customers")).isZero();
    }

    @Test
    void findsPersistedUserByNormalizedEmailUsingV1UniqueIndex() throws Exception {
        String email = "alice.repo@example.com";
        String rawPassword = "strong-password-123";
        UUID userId = registerCustomer("Alice Repo", email, rawPassword);

        Optional<UserCredentials> found = userRepository.findByEmail(email);
        assertThat(found).isPresent();
        assertThat(found.get().id()).isEqualTo(userId);
        assertThat(found.get().email()).isEqualTo(email);
        assertThat(found.get().role()).isEqualTo("CUSTOMER");
        assertThat(passwordEncoder.matches(rawPassword, found.get().passwordHash())).isTrue();

        assertThat(userRepository.findByEmail("missing@example.com")).isEmpty();

        List<String> explainLines = transactionTemplate.execute(status -> {
            jdbcTemplate.execute("SET LOCAL enable_seqscan = off");
            return jdbcTemplate.queryForList(
                    "EXPLAIN SELECT id, email, password_hash, role FROM users WHERE LOWER(email) = ?",
                    String.class,
                    email);
        });
        assertThat(explainLines)
                .isNotNull()
                .anyMatch(line -> line.contains("uq_users_email_lower"));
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

    private int countRows(String table) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        assertThat(count).isNotNull();
        return count;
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

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return value;
    }
}
