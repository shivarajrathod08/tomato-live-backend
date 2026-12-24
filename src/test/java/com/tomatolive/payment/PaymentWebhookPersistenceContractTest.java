package com.tomatolive.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.payment.service.PaymentWebhookEventParser;
import com.tomatolive.payment.service.PaymentWebhookProcessingService;
import com.tomatolive.payment.service.PaymentWebhookSignatureVerifier;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=test-only-jwt-secret-value-at-least-32-bytes",
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=" + PaymentWebhookPersistenceContractTest.TEST_WEBHOOK_SECRET,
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
@Import(PaymentWebhookPersistenceContractTest.FixedClockConfiguration.class)
class PaymentWebhookPersistenceContractTest {

    static final String TEST_WEBHOOK_SECRET = "test-only-webhook-secret-for-persistence-contract";
    private static final String WEBHOOK_PATH = "/api/payments/webhook";
    private static final String STRIPE_SIGNATURE_HEADER = "Stripe-Signature";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T06:00:00Z");
    private static final String VALID_EVENT_JSON = """
            {"eventId":"evt_contract_1","eventType":"payment.succeeded","orderId":"11111111-1111-1111-1111-111111111111","providerReference":"pay_contract_1","amount":448.25,"currency":"INR"}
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

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoSpyBean
    private PaymentWebhookSignatureVerifier signatureVerifier;

    @MockitoSpyBean
    private PaymentWebhookEventParser eventParser;

    @MockitoBean
    private PaymentWebhookProcessingService processingService;

    @BeforeEach
    void resetSpies() {
        clearInvocations(signatureVerifier, eventParser, processingService);
    }

    @Test
    void acknowledgesValidSignedEventWithOkInsteadOfNotImplemented() {
        byte[] rawBody = VALID_EVENT_JSON.getBytes(StandardCharsets.UTF_8);
        String validHeader = signatureHeader(TEST_WEBHOOK_SECRET, rawBody);

        ResponseEntity<String> response = postWebhook(rawBody, validHeader);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        InOrder order = inOrder(signatureVerifier, eventParser, processingService);
        order.verify(signatureVerifier, times(1)).verify(rawBody, validHeader);
        order.verify(eventParser, times(1)).parse(rawBody);
        order.verify(processingService, times(1)).process(any(), eq(rawBody));
    }

    @Test
    void stopsAtUnauthorizedBeforeParsingWhenSignatureIsInvalid() throws Exception {
        byte[] rawBody = VALID_EVENT_JSON.getBytes(StandardCharsets.UTF_8);
        String badHeader = signatureHeader("wrong-secret", rawBody);

        ResponseEntity<String> response = postWebhook(rawBody, badHeader);

        assertStandardError(response, HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE", "Invalid webhook signature.");
        verify(signatureVerifier, times(1)).verify(rawBody, badHeader);
        verify(eventParser, never()).parse(any());
        verify(processingService, never()).process(any(), any());
    }

    @Test
    void stopsAtBadRequestBeforeProcessingWhenEventPayloadIsInvalid() throws Exception {
        byte[] invalidBody = """
                {"eventId":"evt_bad_1","eventType":"payment.refunded","orderId":"11111111-1111-1111-1111-111111111111","providerReference":"pay_bad_1","amount":448.25,"currency":"INR"}
                """.getBytes(StandardCharsets.UTF_8);
        String validHeader = signatureHeader(TEST_WEBHOOK_SECRET, invalidBody);

        ResponseEntity<String> response = postWebhook(invalidBody, validHeader);

        assertStandardError(response, HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_EVENT", "Invalid webhook event payload.");
        InOrder order = inOrder(signatureVerifier, eventParser);
        order.verify(signatureVerifier, times(1)).verify(invalidBody, validHeader);
        order.verify(eventParser, times(1)).parse(invalidBody);
        verify(processingService, never()).process(any(), any());
    }

    private ResponseEntity<String> postWebhook(byte[] rawBody, String signatureHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(STRIPE_SIGNATURE_HEADER, signatureHeader);
        return restTemplate.exchange(
                WEBHOOK_PATH,
                HttpMethod.POST,
                new HttpEntity<>(rawBody, headers),
                String.class);
    }

    private void assertStandardError(
            ResponseEntity<String> response,
            HttpStatus expectedStatus,
            String expectedCode,
            String expectedMessage) throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(expectedStatus);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("status").asInt()).isEqualTo(expectedStatus.value());
        assertThat(json.get("code").asText()).isEqualTo(expectedCode);
        assertThat(json.get("message").asText()).isEqualTo(expectedMessage);
        assertThat(json.get("path").asText()).isEqualTo(WEBHOOK_PATH);
    }

    private String signatureHeader(String secret, byte[] rawBody) {
        long timestamp = FIXED_NOW.getEpochSecond();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to compute test HMAC-SHA256 signature.", exception);
        }
    }
}
