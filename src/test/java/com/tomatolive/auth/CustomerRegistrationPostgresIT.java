package com.tomatolive.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@Tag("postgres")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+")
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
                "spring.flyway.enabled=true"
        })
class CustomerRegistrationPostgresIT {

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
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @BeforeEach
    @AfterEach
    void cleanRegistrationTables() {
        jdbcTemplate.execute("DELETE FROM customers");
        jdbcTemplate.execute("DELETE FROM users");
    }

    @Test
    void registersCustomerPersistsBothRowsAndStoresVerifiableBcryptHash() {
        String rawPassword = "strong-password-123";
        ResponseEntity<String> response = postRegister(
                registerPayload("  Alice  ", "  Alice.Persist@Example.COM  ", rawPassword));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String body = response.getBody();
        assertThat(body)
                .isNotNull()
                .contains("\"name\":\"Alice\"")
                .contains("\"email\":\"alice.persist@example.com\"")
                .contains("\"role\":\"CUSTOMER\"")
                .doesNotContain(rawPassword)
                .doesNotContain("passwordHash")
                .doesNotContain("password_hash")
                .doesNotContain("token")
                .doesNotContain("jwt");

        UUID userId = extractUuid(body, "userId");
        UUID customerId = extractUuid(body, "customerId");

        Map<String, Object> userRow = jdbcTemplate.queryForMap(
                "SELECT id, email, password_hash, role FROM users WHERE id = ?",
                userId);
        assertThat(userRow.get("id")).isEqualTo(userId);
        assertThat(userRow.get("email")).isEqualTo("alice.persist@example.com");
        assertThat(userRow.get("role")).isEqualTo("CUSTOMER");

        String storedHash = (String) userRow.get("password_hash");
        assertThat(storedHash)
                .isNotEqualTo(rawPassword)
                .startsWith("$2");
        assertThat(passwordEncoder.matches(rawPassword, storedHash)).isTrue();
        assertThat(passwordEncoder.matches("wrong-password-123", storedHash)).isFalse();

        Map<String, Object> customerRow = jdbcTemplate.queryForMap(
                "SELECT id, user_id, name FROM customers WHERE id = ?",
                customerId);
        assertThat(customerRow.get("id")).isEqualTo(customerId);
        assertThat(customerRow.get("user_id")).isEqualTo(userId);
        assertThat(customerRow.get("name")).isEqualTo("Alice");
    }

    @Test
    void mapsPostgresUniqueEmailViolationToConflictWithoutCreatingExtraRows() {
        String rawPassword = "strong-password-123";
        ResponseEntity<String> first = postRegister(
                registerPayload("Alice Dup", "alice.dup@example.com", rawPassword));
        ResponseEntity<String> duplicate = postRegister(
                registerPayload("Alice Dup Two", "  ALICE.DUP@EXAMPLE.COM  ", rawPassword));

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(duplicate.getBody())
                .contains("\"status\":409")
                .contains("\"error\":\"CONFLICT\"")
                .contains("\"code\":\"EMAIL_ALREADY_EXISTS\"")
                .contains("\"path\":\"/api/auth/register\"")
                .doesNotContain(rawPassword);

        assertThat(countRows("users")).isEqualTo(1);
        assertThat(countRows("customers")).isEqualTo(1);
    }

    @Test
    void rollsBackUserInsertWhenCustomerInsertFails() {
        String rawPassword = "strong-password-123";
        jdbcTemplate.execute("""
                CREATE FUNCTION fail_customer_insert_for_test()
                RETURNS trigger
                LANGUAGE plpgsql
                AS $$
                BEGIN
                    RAISE EXCEPTION 'forced customer insert failure' USING ERRCODE = '23514';
                END;
                $$
                """);
        jdbcTemplate.execute("""
                CREATE TRIGGER trg_fail_customer_insert_for_test
                BEFORE INSERT ON customers
                FOR EACH ROW
                EXECUTE FUNCTION fail_customer_insert_for_test()
                """);

        try {
            ResponseEntity<String> response = postRegister(
                    registerPayload("Rollback User", "rollback@example.com", rawPassword));

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(response.getBody())
                    .contains("\"status\":500")
                    .contains("\"code\":\"INTERNAL_ERROR\"")
                    .doesNotContain("forced customer insert failure")
                    .doesNotContain(rawPassword);
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS trg_fail_customer_insert_for_test ON customers");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS fail_customer_insert_for_test()");
        }

        assertThat(countRows("users")).isZero();
        assertThat(countRows("customers")).isZero();
    }

    @Test
    void preventsConcurrentDuplicateNormalizedEmailRegistrations() throws Exception {
        String rawPassword = "strong-password-123";
        String firstEmail = "  race.user@example.com  ";
        String secondEmail = "  RACE.USER@EXAMPLE.COM  ";
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return postRegister(registerPayload("Race One", firstEmail, rawPassword));
            }));
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await(10, TimeUnit.SECONDS);
                return postRegister(registerPayload("Race Two", secondEmail, rawPassword));
            }));

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            ResponseEntity<String> first = futures.get(0).get(30, TimeUnit.SECONDS);
            ResponseEntity<String> second = futures.get(1).get(30, TimeUnit.SECONDS);

            List<HttpStatus> statuses = List.of(
                    HttpStatus.valueOf(first.getStatusCode().value()),
                    HttpStatus.valueOf(second.getStatusCode().value()));
            assertThat(statuses).containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.CONFLICT);

            ResponseEntity<String> winner = first.getStatusCode() == HttpStatus.CREATED ? first : second;
            ResponseEntity<String> conflict = first.getStatusCode() == HttpStatus.CONFLICT ? first : second;

            assertThat(conflict.getBody())
                    .contains("\"status\":409")
                    .contains("\"code\":\"EMAIL_ALREADY_EXISTS\"")
                    .doesNotContain(rawPassword);

            UUID winningUserId = extractUuid(winner.getBody(), "userId");
            UUID winningCustomerId = extractUuid(winner.getBody(), "customerId");
            assertThat(countRows("users")).isEqualTo(1);
            assertThat(countRows("customers")).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT user_id FROM customers WHERE id = ?",
                    UUID.class,
                    winningCustomerId)).isEqualTo(winningUserId);
        }
    }

    private int countRows(String table) {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        assertThat(count).isNotNull();
        return count;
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

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return value;
    }
}
