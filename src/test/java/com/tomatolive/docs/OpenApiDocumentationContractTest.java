package com.tomatolive.docs;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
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
                "management.health.redis.enabled=false",
                "spring.flyway.enabled=false"
        })
@Import(OpenApiDocumentationContractTest.FixedClockConfiguration.class)
class OpenApiDocumentationContractTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T19:00:00Z");

    @TestConfiguration
    static class FixedClockConfiguration {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void docsEntryPointServesInteractiveDocumentationWithoutAuthentication() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/docs"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        assertThat(contentType).containsIgnoringCase("text/html");
        assertThat(response.body()).containsIgnoringCase("swagger");
    }

    @Test
    void openApiJsonIsPublicAndDeclaresMetadataAndBearerSecurity() throws Exception {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode spec = objectMapper.readTree(response.getBody());
        assertThat(spec.get("openapi").asText()).startsWith("3.");
        assertThat(spec.path("info").path("title").asText()).containsIgnoringCase("Tomato Live");
        assertThat(spec.path("info").path("version").asText()).isNotBlank();

        JsonNode bearerScheme = spec.path("components").path("securitySchemes").path("bearerAuth");
        assertThat(bearerScheme.path("type").asText()).isEqualTo("http");
        assertThat(bearerScheme.path("scheme").asText()).isEqualTo("bearer");
        assertThat(bearerScheme.path("bearerFormat").asText()).isEqualTo("JWT");
    }

    @Test
    void openApiDocumentDescribesAllRequiredEvaluatorEndpointsAndContracts() throws Exception {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode spec = objectMapper.readTree(response.getBody());
        JsonNode paths = spec.path("paths");

        assertThat(paths.path("/api/auth/register").has("post")).isTrue();
        assertThat(paths.path("/api/auth/login").has("post")).isTrue();
        assertThat(paths.path("/api/orders").has("post")).isTrue();
        assertThat(paths.path("/api/orders/{id}").has("get")).isTrue();
        assertThat(paths.path("/api/orders/{id}/status").has("post")).isTrue();
        assertThat(paths.path("/api/orders/{orderId}/ready").has("post")).isTrue();
        assertThat(paths.path("/api/riders/me/availability").has("put")).isTrue();
        assertThat(paths.path("/api/riders/me/location").has("put")).isTrue();
        assertThat(paths.path("/api/riders/{id}/location").has("post")).isTrue();
        assertThat(paths.path("/api/riders/{id}/offers").has("get")).isTrue();
        assertThat(paths.path("/api/riders/{id}/offers/{offerId}/accept").has("post")).isTrue();
        assertThat(paths.path("/api/payments/webhook").has("post")).isTrue();
        assertThat(paths.path("/api/orders/{id}/track").has("get")).isTrue();
        assertThat(paths.has("/api/eval/actors")).isFalse();

        JsonNode trackContent = paths.path("/api/orders/{id}/track")
                .path("get").path("responses").path("200").path("content");
        assertThat(trackContent.has(MediaType.TEXT_EVENT_STREAM_VALUE)).isTrue();

        JsonNode webhookPost = paths.path("/api/payments/webhook").path("post");
        assertThat(webhookPost.toString()).contains("X-Signature");
        assertThat(spec.path("components").path("schemas").has("ApiError")).isTrue();
    }

    @Test
    void keepsProtectedEndpointsAuthenticatedAndEvalBootstrapDisabled() {
        UUID id = UUID.randomUUID();
        assertThat(restTemplate.getForEntity("/api/orders/" + id, String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.getForEntity("/api/riders/" + id + "/offers", String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.getForEntity("/api/orders/" + id + "/track", String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> createOrder = restTemplate.exchange(
                "/api/orders", HttpMethod.POST, new HttpEntity<>("{}", headers), String.class);
        assertThat(createOrder.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        ResponseEntity<String> evalBootstrap = restTemplate.exchange(
                "/api/eval/actors", HttpMethod.POST, new HttpEntity<>("{}", headers), String.class);
        assertThat(evalBootstrap.getStatusCode().value()).isIn(401, 404);
    }
}
