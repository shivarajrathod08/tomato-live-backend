package com.tomatolive.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import com.tomatolive.auth.repository.UserRepository;
import com.tomatolive.customer.repository.CustomerRepository;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=test-only-jwt-secret-value-at-least-32-bytes",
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
class AuthRegistrationContractTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private CustomerRepository customerRepository;

    @MockitoBean
    private PlatformTransactionManager transactionManager;

    private final Set<String> registeredEmails = ConcurrentHashMap.newKeySet();

    @BeforeEach
    void setUpRepositories() {
        registeredEmails.clear();
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(invocation -> new SimpleTransactionStatus());
        doAnswer(invocation -> {
            String email = invocation.getArgument(1);
            if (!registeredEmails.add(email)) {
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
    }

    @Test
    void registersCustomerWithNormalizedEmailAndSafeResponseFieldsOnly() {
        String rawPassword = "strong-password-123";
        String body = registerPayload("  Alice  ", "  Alice@Example.COM  ", rawPassword);

        ResponseEntity<String> response = postRegister(body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody())
                .contains("\"email\":\"alice@example.com\"")
                .contains("\"name\":\"Alice\"")
                .contains("\"role\":\"CUSTOMER\"")
                .contains("\"userId\"")
                .contains("\"customerId\"")
                .doesNotContain(rawPassword)
                .doesNotContain("passwordHash")
                .doesNotContain("password_hash")
                .doesNotContain("token")
                .doesNotContain("jwt");
        assertThat(extractUuid(response.getBody(), "userId")).isNotNull();
        assertThat(extractUuid(response.getBody(), "customerId")).isNotNull();
    }

    @Test
    void normalizesEmailUsingLocaleRootRegardlessOfDefaultLocale() {
        Locale originalLocale = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            ResponseEntity<String> response = postRegister(
                    registerPayload("Ipek", "  ALICE.INFO@EXAMPLE.COM  ", "strong-password-123"));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(response.getBody()).contains("\"email\":\"alice.info@example.com\"");
        } finally {
            Locale.setDefault(originalLocale);
        }
    }

    @Test
    void rejectsDuplicateNormalizedEmailWithStandardizedConflictError() {
        String rawPassword = "strong-password-123";
        ResponseEntity<String> first = postRegister(
                registerPayload("Alice Dup", "alice.dup@example.com", rawPassword));
        ResponseEntity<String> duplicate = postRegister(
                registerPayload("Alice Dup", "  ALICE.DUP@EXAMPLE.COM  ", rawPassword));

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(duplicate.getBody())
                .contains("\"status\":409")
                .contains("\"error\":\"CONFLICT\"")
                .contains("\"code\":\"EMAIL_ALREADY_EXISTS\"")
                .contains("\"path\":\"/api/auth/register\"")
                .doesNotContain(rawPassword);
    }

    @Test
    void forcesCustomerRoleWhenClientAttemptsRoleEscalation() {
        String rawPassword = "strong-password-123";
        String body = """
                {
                  "name": "Bob",
                  "email": "bob@example.com",
                  "password": "%s",
                  "role": "ADMIN"
                }
                """.formatted(rawPassword);

        ResponseEntity<String> response = postRegister(body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody())
                .contains("\"role\":\"CUSTOMER\"")
                .doesNotContain("\"ADMIN\"")
                .doesNotContain(rawPassword);
    }

    @Test
    void acceptsPasswordAtExactMinimum8Characters() {
        String password = "12345678";
        ResponseEntity<String> response = postRegister(
                registerPayload("Min Pass", "minpass@example.com", password));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).doesNotContain(password);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "éééééééééééééééééééééééééééééééééééé",
            "🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑"
    })
    void acceptsPasswordsAtExact72Utf8ByteBoundary(String password) {
        assertThat(password.getBytes(StandardCharsets.UTF_8)).hasSize(72);
        String email = "boundary-" + UUID.randomUUID() + "@example.com";

        ResponseEntity<String> response = postRegister(registerPayload("Boundary", email, password));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).doesNotContain(password);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "ééééééééééééééééééééééééééééééééééééé",
            "🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑🔑"
    })
    void rejectsPasswordsExceeding72Utf8BytesWithoutExposingPassword(String password) {
        assertThat(password.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(72);

        ResponseEntity<String> response = postRegister(
                registerPayload("Too Long", "toolong@example.com", password));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody())
                .contains("\"status\":400")
                .contains("\"code\":\"VALIDATION_ERROR\"")
                .contains("\"path\":\"/api/auth/register\"")
                .contains("password:")
                .doesNotContain(password);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "not-an-email", "alice@"})
    void rejectsBlankAndInvalidEmailsWithStandardizedValidationError(String email) {
        String rawPassword = "strong-password-123";

        ResponseEntity<String> response = postRegister(registerPayload("Alice", email, rawPassword));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody())
                .contains("\"status\":400")
                .contains("\"error\":\"BAD_REQUEST\"")
                .contains("\"code\":\"VALIDATION_ERROR\"")
                .contains("\"path\":\"/api/auth/register\"")
                .contains("email:")
                .doesNotContain(rawPassword);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "       ", "1234567"})
    void rejectsBlankAndShortPasswordsWithoutExposingPassword(String password) {
        ResponseEntity<String> response = postRegister(
                registerPayload("Alice", "shortpass@example.com", password));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody())
                .contains("\"status\":400")
                .contains("\"code\":\"VALIDATION_ERROR\"")
                .contains("\"path\":\"/api/auth/register\"")
                .contains("password:");
        if (!password.isBlank()) {
            assertThat(response.getBody()).doesNotContain(password);
        }
    }

    @Test
    void rejectsBlankNameWithStandardizedValidationError() {
        String rawPassword = "strong-password-123";

        ResponseEntity<String> response = postRegister(
                registerPayload("   ", "blankname@example.com", rawPassword));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody())
                .contains("\"status\":400")
                .contains("\"code\":\"VALIDATION_ERROR\"")
                .contains("\"path\":\"/api/auth/register\"")
                .contains("name:")
                .doesNotContain(rawPassword);
    }

    private String registerPayload(String name, String email, String password) {
        return """
                {
                  "name": "%s",
                  "email": "%s",
                  "password": "%s"
                }
                """.formatted(name, email, password);
    }

    private ResponseEntity<String> postRegister(String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity(
                "/api/auth/register",
                new HttpEntity<>(jsonBody, headers),
                String.class);
    }

    private UUID extractUuid(String json, String fieldName) {
        String marker = "\"" + fieldName + "\":\"";
        int start = json.indexOf(marker);
        assertThat(start).as("Missing JSON field %s in %s", fieldName, json).isGreaterThanOrEqualTo(0);
        int valueStart = start + marker.length();
        int valueEnd = json.indexOf('"', valueStart);
        return UUID.fromString(json.substring(valueStart, valueEnd));
    }
}
