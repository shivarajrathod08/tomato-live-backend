package com.tomatolive.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.payment.dto.VerifiedPaymentEvent;
import com.tomatolive.payment.service.PaymentWebhookEventParser;
import com.tomatolive.payment.service.PaymentWebhookProcessingService;
import com.tomatolive.payment.service.PaymentWebhookSignatureVerifier;
import com.tomatolive.shared.exception.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
                "tomato.payment.webhook-secret=" + EvaluatorPaymentWebhookCompatibilityTest.TEST_WEBHOOK_SECRET,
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
@Import(EvaluatorPaymentWebhookCompatibilityTest.FixedClockConfiguration.class)
class EvaluatorPaymentWebhookCompatibilityTest {

    static final String TEST_WEBHOOK_SECRET = "test-only-evaluator-webhook-secret";
    private static final String WEBHOOK_PATH = "/api/payments/webhook";
    private static final String X_SIGNATURE_HEADER = "X-Signature";
    private static final String STRIPE_SIGNATURE_HEADER = "Stripe-Signature";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T17:00:00Z");
    private static final UUID ORDER_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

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

    @Autowired
    private PaymentWebhookEventParser eventParser;

    @MockitoSpyBean
    private PaymentWebhookSignatureVerifier signatureVerifier;

    @MockitoBean
    private PaymentWebhookProcessingService processingService;

    @BeforeEach
    void resetMocks() {
        clearInvocations(signatureVerifier, processingService);
    }

    @Test
    void acceptsEvaluatorXSignatureWithExactRawNestedPayloadAndDefaultsCurrencyToInr() throws Exception {
        byte[] rawBody = ("{\n"
                + "  \"id\": \"evt_eval_1\",\n"
                + "  \"type\": \"payment.succeeded\",\n"
                + "  \"data\": {\n"
                + "    \"order_id\": \"" + ORDER_ID + "\",\n"
                + "    \"amount\": 499.00\n"
                + "  }\n"
                + "}").getBytes(StandardCharsets.UTF_8);
        String header = sign(TEST_WEBHOOK_SECRET, rawBody);

        ResponseEntity<String> response = postWithHeader(X_SIGNATURE_HEADER, header, rawBody);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        ArgumentCaptor<byte[]> verifiedBodyCaptor = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<VerifiedPaymentEvent> eventCaptor = ArgumentCaptor.forClass(VerifiedPaymentEvent.class);
        verify(signatureVerifier, times(1)).verify(verifiedBodyCaptor.capture(), eq(header));
        verify(processingService, times(1)).process(eventCaptor.capture(), eq(rawBody));
        assertThat(verifiedBodyCaptor.getValue()).isEqualTo(rawBody);
        VerifiedPaymentEvent event = eventCaptor.getValue();
        assertThat(event.eventId()).isEqualTo("evt_eval_1");
        assertThat(event.eventType()).isEqualTo("payment.succeeded");
        assertThat(event.orderId()).isEqualTo(ORDER_ID);
        assertThat(event.amount()).isEqualByComparingTo("499.00");
        assertThat(event.currency()).isEqualTo("INR");
        assertThat(event.providerReference()).isNotBlank();
    }

    @Test
    void acceptsEvaluatorPaymentFailedPayloadAndPreservesExplicitCurrency() {
        byte[] rawBody = ("""
                {"id":"evt_eval_fail","type":"payment.failed","data":{"order_id":"%s","amount":120.50,"currency":"USD"}}
                """.formatted(ORDER_ID)).getBytes(StandardCharsets.UTF_8);

        VerifiedPaymentEvent event = eventParser.parse(rawBody);

        assertThat(event.eventId()).isEqualTo("evt_eval_fail");
        assertThat(event.eventType()).isEqualTo("payment.failed");
        assertThat(event.orderId()).isEqualTo(ORDER_ID);
        assertThat(event.amount()).isEqualByComparingTo("120.50");
        assertThat(event.currency()).isEqualTo("USD");
        assertThat(event.providerReference()).isNotBlank();
    }

    @Test
    void keepsLegacyFlatPayloadRejectingMissingCurrencyAndProviderReference() {
        byte[] missingCurrency = ("""
                {"eventId":"evt_leg_1","eventType":"payment.succeeded","orderId":"%s","providerReference":"pay_1","amount":100.00}
                """.formatted(ORDER_ID)).getBytes(StandardCharsets.UTF_8);
        byte[] missingProviderRef = ("""
                {"eventId":"evt_leg_2","eventType":"payment.succeeded","orderId":"%s","amount":100.00,"currency":"INR"}
                """.formatted(ORDER_ID)).getBytes(StandardCharsets.UTF_8);

        assertInvalidEventException(missingCurrency);
        assertInvalidEventException(missingProviderRef);
    }

    @Test
    void rejectsInvalidXSignatureAndTamperedBodyBeforeParsing() throws Exception {
        byte[] originalBody = ("""
                {"id":"evt_sig","type":"payment.succeeded","data":{"order_id":"%s","amount":499.00}}
                """.formatted(ORDER_ID)).getBytes(StandardCharsets.UTF_8);
        byte[] tamperedBody = ("""
                {"id":"evt_sig","type":"payment.succeeded","data":{"order_id":"%s","amount":1.00}}
                """.formatted(ORDER_ID)).getBytes(StandardCharsets.UTF_8);

        String wrongSecretHeader = sign("wrong-secret", originalBody);
        ResponseEntity<String> wrongSecretResponse = postWithHeader(X_SIGNATURE_HEADER, wrongSecretHeader, originalBody);
        assertStandardError(wrongSecretResponse, HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE");

        String originalHeader = sign(TEST_WEBHOOK_SECRET, originalBody);
        ResponseEntity<String> tamperedResponse = postWithHeader(X_SIGNATURE_HEADER, originalHeader, tamperedBody);
        assertStandardError(tamperedResponse, HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE");
        verify(processingService, never()).process(any(), any());
    }

    @Test
    void rejectsDuplicateXSignatureHeadersAndConflictingSignatureHeaders() throws Exception {
        byte[] rawBody = ("""
                {"id":"evt_dup","type":"payment.succeeded","data":{"order_id":"%s","amount":499.00}}
                """.formatted(ORDER_ID)).getBytes(StandardCharsets.UTF_8);
        String validHeader = sign(TEST_WEBHOOK_SECRET, rawBody);
        String badHeader = sign("wrong-secret", rawBody);

        HttpHeaders duplicateHeaders = new HttpHeaders();
        duplicateHeaders.setContentType(MediaType.APPLICATION_JSON);
        duplicateHeaders.add(X_SIGNATURE_HEADER, validHeader);
        duplicateHeaders.add(X_SIGNATURE_HEADER, badHeader);
        ResponseEntity<String> duplicateResponse = restTemplate.exchange(
                WEBHOOK_PATH, HttpMethod.POST, new HttpEntity<>(rawBody, duplicateHeaders), String.class);
        assertStandardError(duplicateResponse, HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE");

        HttpHeaders conflictingHeaders = new HttpHeaders();
        conflictingHeaders.setContentType(MediaType.APPLICATION_JSON);
        conflictingHeaders.set(X_SIGNATURE_HEADER, validHeader);
        conflictingHeaders.set(STRIPE_SIGNATURE_HEADER, badHeader);
        ResponseEntity<String> conflictingResponse = restTemplate.exchange(
                WEBHOOK_PATH, HttpMethod.POST, new HttpEntity<>(rawBody, conflictingHeaders), String.class);
        assertStandardError(conflictingResponse, HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE");
        verify(processingService, never()).process(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"id\":\"evt_bad\",\"type\":\"payment.succeeded\"}",
            "{\"id\":\"evt_bad\",\"type\":\"payment.succeeded\",\"data\":\"not-an-object\"}",
            "{\"id\":\"evt_bad\",\"type\":\"payment.succeeded\",\"data\":{\"amount\":499.00}}",
            "{\"id\":\"evt_bad\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"bad-uuid\",\"amount\":499.00}}",
            "{\"id\":\"evt_bad\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"22222222-2222-2222-2222-222222222222\"}}",
            "{\"id\":\"evt_bad\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"22222222-2222-2222-2222-222222222222\",\"amount\":-5.00}}",
            "{\"id\":\"evt_bad\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"22222222-2222-2222-2222-222222222222\",\"amount\":\"499.00\"}}",
            "{\"id\":\"evt_bad\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"22222222-2222-2222-2222-222222222222\",\"amount\":499.00,\"currency\":\"inr\"}}",
            "{\"id\":\"evt_bad\",\"type\":\"payment.refunded\",\"data\":{\"order_id\":\"22222222-2222-2222-2222-222222222222\",\"amount\":499.00}}",
            "{\"id\":\"evt_bad\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"22222222-2222-2222-2222-222222222222\",\"amount\":499.00,\"amount\":1.00}}"
    })
    void rejectsMalformedOrInvalidEvaluatorPayloadsWithInvalidWebhookEvent(String json) throws Exception {
        byte[] rawBody = json.getBytes(StandardCharsets.UTF_8);
        String validHeader = sign(TEST_WEBHOOK_SECRET, rawBody);

        ResponseEntity<String> response = postWithHeader(X_SIGNATURE_HEADER, validHeader, rawBody);

        assertStandardError(response, HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_EVENT");
        verify(processingService, never()).process(any(), any());
    }

    @Test
    void preservesExistingStripeSignatureWithLegacyPayload() throws Exception {
        byte[] rawBody = ("""
                {"eventId":"evt_stripe_legacy","eventType":"payment.succeeded","orderId":"%s","providerReference":"pay_legacy","amount":250.00,"currency":"INR"}
                """.formatted(ORDER_ID)).getBytes(StandardCharsets.UTF_8);
        String header = sign(TEST_WEBHOOK_SECRET, rawBody);

        ResponseEntity<String> response = postWithHeader(STRIPE_SIGNATURE_HEADER, header, rawBody);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(processingService, times(1)).process(any(), eq(rawBody));
    }

    private ResponseEntity<String> postWithHeader(String headerName, String headerValue, byte[] rawBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (headerValue != null) {
            headers.set(headerName, headerValue);
        }
        return restTemplate.exchange(WEBHOOK_PATH, HttpMethod.POST, new HttpEntity<>(rawBody, headers), String.class);
    }

    private void assertInvalidEventException(byte[] rawBody) {
        assertThatThrownBy(() -> eventParser.parse(rawBody))
                .isInstanceOf(ApiException.class)
                .satisfies(error -> {
                    ApiException apiException = (ApiException) error;
                    assertThat(apiException.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(apiException.getCode()).isEqualTo("INVALID_WEBHOOK_EVENT");
                });
    }

    private void assertStandardError(ResponseEntity<String> response, HttpStatus expectedStatus, String expectedCode)
            throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(expectedStatus);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("status").asInt()).isEqualTo(expectedStatus.value());
        assertThat(json.get("code").asText()).isEqualTo(expectedCode);
    }

    private String sign(String secret, byte[] rawBody) {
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
