package com.tomatolive.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=test-only-jwt-secret-value-at-least-32-bytes",
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.database.url=jdbc:postgresql://localhost:5432/tomatolive",
                "tomato.database.username=test-db-user",
                "tomato.database.password=test-only-db-password",
                "management.health.db.enabled=false",
                "spring.flyway.enabled=false"
        })
class AuthRegistrationContractTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    void registersCustomerWithNormalizedEmailAndSafeResponseFieldsOnly() {
        String rawPassword = "strong-password-123";
        String body = """
                {
                  "name": "  Alice  ",
                  "email": "  Alice@Example.COM  ",
                  "password": "%s"
                }
                """.formatted(rawPassword);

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

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "not-an-email", "alice@"})
    void rejectsBlankAndInvalidEmailsWithStandardizedValidationError(String email) {
        String rawPassword = "strong-password-123";
        String body = """
                {
                  "name": "Alice",
                  "email": "%s",
                  "password": "%s"
                }
                """.formatted(email, rawPassword);

        ResponseEntity<String> response = postRegister(body);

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
        String body = """
                {
                  "name": "Alice",
                  "email": "alice@example.com",
                  "password": "%s"
                }
                """.formatted(password);

        ResponseEntity<String> response = postRegister(body);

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
        String body = """
                {
                  "name": "   ",
                  "email": "alice@example.com",
                  "password": "%s"
                }
                """.formatted(rawPassword);

        ResponseEntity<String> response = postRegister(body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody())
                .contains("\"status\":400")
                .contains("\"code\":\"VALIDATION_ERROR\"")
                .contains("\"path\":\"/api/auth/register\"")
                .contains("name:")
                .doesNotContain(rawPassword);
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
