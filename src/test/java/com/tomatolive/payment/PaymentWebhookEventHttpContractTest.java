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
import org.mockito.ArgumentCaptor;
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
                "tomato.payment.webhook-secret=" + PaymentWebhookEventHttpContractTest.TEST_WEBHOOK_SECRET,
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
@Import(PaymentWebhookEventHttpContractTest.FixedClockConfiguration.class)
class PaymentWebhookEventHttpContractTest {

    static final String TEST_WEBHOOK_SECRET = "test-only-webhook-secret-for-event-parsing";
    private static final String WEBHOOK_PATH = "/api/payments/webhook";
    private static final String STRIPE_SIGNATURE_HEADER = "Stripe-Signature";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T05:00:00Z");
    private static final String VALID_EVENT_JSON = """
            {"eventId":"evt_http_1","eventType":"payment.succeeded","orderId":"11111111-1111-1111-1111-111111111111","providerReference":"pay_ref_1","amount":448.25,"currency":"INR"}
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
    void resetSpy() {
        clearInvocations(signatureVerifier, eventParser, processingService);
    }

    @Test
    void rejectsMalformedJsonWithInvalidSignatureBeforeParsing() throws Exception {
        byte[] malformedBody = "{not-valid-json".getBytes(StandardCharsets.UTF_8);
        String badHeader = signatureHeader("wrong-secret", malformedBody);

        ResponseEntity<String> response = postWebhook(malformedBody, badHeader);

        assertStandardError(response, HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE", "Invalid webhook signature.");
        verify(signatureVerifier, times(1)).verify(malformedBody, badHeader);
        verify(eventParser, never()).parse(any());
    }

    @Test
    void rejectsMalformedJsonWithValidSignatureAsInvalidWebhookEvent() throws Exception {
        byte[] malformedBody = "{not-valid-secret-marker".getBytes(StandardCharsets.UTF_8);
        String validHeader = signatureHeader(TEST_WEBHOOK_SECRET, malformedBody);

        ResponseEntity<String> response = postWebhook(malformedBody, validHeader);

        assertStandardError(response, HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_EVENT", "Invalid webhook event payload.");
        assertThat(response.getBody()).doesNotContain("secret-marker");
        InOrder order = inOrder(signatureVerifier, eventParser);
        order.verify(signatureVerifier, times(1)).verify(malformedBody, validHeader);
        order.verify(eventParser, times(1)).parse(malformedBody);
    }

    @Test
    void rejectsUnsupportedEventWithValidSignatureAsInvalidWebhookEvent() throws Exception {
        byte[] unsupportedBody = """
                {"eventId":"evt_2","eventType":"payment.refunded","orderId":"11111111-1111-1111-1111-111111111111","providerReference":"pay_ref_2","amount":100.00,"currency":"INR"}
                """.getBytes(StandardCharsets.UTF_8);
        String validHeader = signatureHeader(TEST_WEBHOOK_SECRET, unsupportedBody);

        ResponseEntity<String> response = postWebhook(unsupportedBody, validHeader);

        assertStandardError(response, HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_EVENT", "Invalid webhook event payload.");
        InOrder order = inOrder(signatureVerifier, eventParser);
        order.verify(signatureVerifier, times(1)).verify(unsupportedBody, validHeader);
        order.verify(eventParser, times(1)).parse(unsupportedBody);
    }

    @Test
    void acceptsValidSignedEventAndDelegatesToProcessing() throws Exception {
        byte[] rawBody = VALID_EVENT_JSON.getBytes(StandardCharsets.UTF_8);
        String validHeader = signatureHeader(TEST_WEBHOOK_SECRET, rawBody);

        ResponseEntity<String> response = postWebhook(rawBody, validHeader);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        ArgumentCaptor<byte[]> verifiedBodyCaptor = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<byte[]> parsedBodyCaptor = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<byte[]> processedBodyCaptor = ArgumentCaptor.forClass(byte[].class);
        InOrder order = inOrder(signatureVerifier, eventParser, processingService);
        order.verify(signatureVerifier, times(1)).verify(verifiedBodyCaptor.capture(), eq(validHeader));
        order.verify(eventParser, times(1)).parse(parsedBodyCaptor.capture());
        order.verify(processingService, times(1)).process(any(), processedBodyCaptor.capture());
        assertThat(verifiedBodyCaptor.getValue()).isEqualTo(rawBody);
        assertThat(parsedBodyCaptor.getValue()).isEqualTo(rawBody);
        assertThat(processedBodyCaptor.getValue()).isEqualTo(rawBody);
    }

    @Test
    void rejectsValidEventPayloadWithInvalidSignature() throws Exception {
        byte[] rawBody = VALID_EVENT_JSON.getBytes(StandardCharsets.UTF_8);
        String badHeader = signatureHeader("wrong-secret", rawBody);

        ResponseEntity<String> response = postWebhook(rawBody, badHeader);

        assertStandardError(response, HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE", "Invalid webhook signature.");
        verify(signatureVerifier, times(1)).verify(rawBody, badHeader);
        verify(eventParser, never()).parse(any());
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
        assertThat(response.getHeaders().getContentType()).isNotNull();
        assertThat(response.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        assertThat(response.getBody()).doesNotContain(TEST_WEBHOOK_SECRET);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("status").asInt()).isEqualTo(expectedStatus.value());
        assertThat(json.get("error").asText()).isEqualTo(expectedStatus.name());
        assertThat(json.get("code").asText()).isEqualTo(expectedCode);
        assertThat(json.get("message").asText()).isEqualTo(expectedMessage);
        assertThat(json.get("path").asText()).isEqualTo(WEBHOOK_PATH);
        assertThat(json.get("details").isEmpty()).isTrue();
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
