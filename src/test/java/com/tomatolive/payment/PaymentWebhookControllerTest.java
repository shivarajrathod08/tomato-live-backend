package com.tomatolive.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=test-only-jwt-secret-value-at-least-32-bytes",
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=" + PaymentWebhookControllerTest.TEST_WEBHOOK_SECRET,
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.database.url=jdbc:postgresql://localhost:5432/tomatolive",
                "tomato.database.username=test-db-user",
                "tomato.database.password=test-only-db-password",
                "management.health.db.enabled=false",
                "spring.flyway.enabled=false"
        })
@Import(PaymentWebhookControllerTest.FixedClockConfiguration.class)
class PaymentWebhookControllerTest {

    static final String TEST_WEBHOOK_SECRET = "test-only-webhook-secret-for-http-boundary";
    private static final String WEBHOOK_PATH = "/api/payments/webhook";
    private static final String STRIPE_SIGNATURE_HEADER = "Stripe-Signature";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-23T10:00:00Z");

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

    @BeforeEach
    void resetSpy() {
        clearInvocations(signatureVerifier);
    }

    @Test
    void rejectsMissingStripeSignatureHeaderWithInvalidWebhookSignature() throws Exception {
        byte[] rawBody = "{\"id\":\"evt_missing\"}".getBytes(StandardCharsets.UTF_8);

        ResponseEntity<String> response = postWebhook(rawBody, null);

        assertInvalidSignatureResponse(response, null);
        verify(signatureVerifier, times(1)).verify(eq(rawBody), any());
    }

    @Test
    void rejectsBlankStripeSignatureHeaderWithInvalidWebhookSignature() throws Exception {
        byte[] rawBody = "{\"id\":\"evt_blank\"}".getBytes(StandardCharsets.UTF_8);
        String blankHeader = "   ";

        ResponseEntity<String> response = postWebhook(rawBody, blankHeader);

        assertInvalidSignatureResponse(response, null);
        ArgumentCaptor<byte[]> bodyCaptor = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<String> headerCaptor = ArgumentCaptor.forClass(String.class);
        verify(signatureVerifier, times(1)).verify(bodyCaptor.capture(), headerCaptor.capture());
        assertThat(bodyCaptor.getValue()).isEqualTo(rawBody);
        assertThat(headerCaptor.getValue()).isNotNull().isBlank();
    }

    @Test
    void rejectsInvalidSignatureWithStandardizedUnauthorizedError() throws Exception {
        byte[] rawBody = "{\"id\":\"evt_bad\"}".getBytes(StandardCharsets.UTF_8);
        long timestamp = FIXED_NOW.getEpochSecond();
        String wrongSig = computeHmacSha256Hex("wrong-webhook-secret", timestamp, rawBody);
        String header = "t=" + timestamp + ",v1=" + wrongSig;

        ResponseEntity<String> response = postWebhook(rawBody, header);

        assertInvalidSignatureResponse(response, wrongSig);
        verify(signatureVerifier, times(1)).verify(rawBody, header);
    }

    @Test
    void rejectsModifiedBodyWithOriginalSignature() throws Exception {
        byte[] originalBody = "{\"id\":\"evt_orig\",\"amount\":100.00}".getBytes(StandardCharsets.UTF_8);
        byte[] modifiedBody = "{\"id\":\"evt_orig\",\"amount\":999.00}".getBytes(StandardCharsets.UTF_8);
        long timestamp = FIXED_NOW.getEpochSecond();
        String sig = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, originalBody);
        String header = "t=" + timestamp + ",v1=" + sig;

        ResponseEntity<String> response = postWebhook(modifiedBody, header);

        assertInvalidSignatureResponse(response, sig);
        ArgumentCaptor<byte[]> bodyCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(signatureVerifier, times(1)).verify(bodyCaptor.capture(), eq(header));
        assertThat(bodyCaptor.getValue()).isEqualTo(modifiedBody);
    }

    @Test
    void acceptsValidSignatureAndStopsAtExplicitNotImplementedBoundary() throws Exception {
        byte[] rawBody = """
                {"eventId":"evt_valid","eventType":"payment.succeeded","orderId":"11111111-1111-1111-1111-111111111111","providerReference":"pay_valid","amount":125.00,"currency":"INR"}
                """.getBytes(StandardCharsets.UTF_8);
        String header = validSignatureHeader(rawBody);

        ResponseEntity<String> response = postWebhook(rawBody, header);

        assertNotImplementedBoundary(response);
        ArgumentCaptor<byte[]> bodyCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(signatureVerifier, times(1)).verify(bodyCaptor.capture(), eq(header));
        assertThat(bodyCaptor.getValue()).isEqualTo(rawBody);
    }

    @Test
    void preservesExactJsonWhitespaceAndNewlinesPassedToVerifier() throws Exception {
        byte[] rawBody = "{\n  \"eventId\" : \"evt_ws\" ,\n  \"eventType\" : \"payment.succeeded\" ,\n  \"orderId\" : \"11111111-1111-1111-1111-111111111111\" ,\n  \"providerReference\" : \"pay_ws\" ,\n  \"amount\" : 448.25 ,\n  \"currency\" : \"INR\"  \n}".getBytes(StandardCharsets.UTF_8);
        String header = validSignatureHeader(rawBody);

        ResponseEntity<String> response = postWebhook(rawBody, header);

        assertNotImplementedBoundary(response);
        ArgumentCaptor<byte[]> bodyCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(signatureVerifier, times(1)).verify(bodyCaptor.capture(), eq(header));
        assertThat(bodyCaptor.getValue()).isEqualTo(rawBody);
    }

    @Test
    void preservesUtf8MultibytePayloadBytesPassedToVerifier() throws Exception {
        byte[] rawBody = "{\"eventId\":\"evt_utf8\",\"eventType\":\"payment.succeeded\",\"orderId\":\"11111111-1111-1111-1111-111111111111\",\"providerReference\":\"pay_utf8\",\"amount\":199.50,\"currency\":\"INR\",\"note\":\"Crème Brûlée 🍕\"}".getBytes(StandardCharsets.UTF_8);
        String header = validSignatureHeader(rawBody);

        ResponseEntity<String> response = postWebhook(rawBody, header);

        assertNotImplementedBoundary(response);
        ArgumentCaptor<byte[]> bodyCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(signatureVerifier, times(1)).verify(bodyCaptor.capture(), eq(header));
        assertThat(bodyCaptor.getValue()).isEqualTo(rawBody);
    }

    @Test
    void verifiesSignatureBeforeParsingMalformedJson() throws Exception {
        byte[] malformedBody = "{not-valid-json".getBytes(StandardCharsets.UTF_8);
        long timestamp = FIXED_NOW.getEpochSecond();
        String badSig = computeHmacSha256Hex("wrong-secret", timestamp, malformedBody);
        String badHeader = "t=" + timestamp + ",v1=" + badSig;

        ResponseEntity<String> invalidResponse = postWebhook(malformedBody, badHeader);
        assertInvalidSignatureResponse(invalidResponse, badSig);
        ArgumentCaptor<byte[]> firstCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(signatureVerifier, times(1)).verify(firstCaptor.capture(), eq(badHeader));
        assertThat(firstCaptor.getValue()).isEqualTo(malformedBody);

        clearInvocations(signatureVerifier);
        String validHeader = validSignatureHeader(malformedBody);

        ResponseEntity<String> validResponse = postWebhook(malformedBody, validHeader);
        assertInvalidEventResponse(validResponse);
        ArgumentCaptor<byte[]> secondCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(signatureVerifier, times(1)).verify(secondCaptor.capture(), eq(validHeader));
        assertThat(secondCaptor.getValue()).isEqualTo(malformedBody);
    }

    @Test
    void rejectsDuplicateStripeSignatureHeadersWithInvalidWebhookSignature() throws Exception {
        byte[] rawBody = "{\"id\":\"evt_dup_hdr\"}".getBytes(StandardCharsets.UTF_8);
        String validHeader = validSignatureHeader(rawBody);
        long timestamp = FIXED_NOW.getEpochSecond();
        String wrongSig = computeHmacSha256Hex("wrong-secret", timestamp, rawBody);
        String invalidHeader = "t=" + timestamp + ",v1=" + wrongSig;

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add(STRIPE_SIGNATURE_HEADER, validHeader);
        headers.add(STRIPE_SIGNATURE_HEADER, invalidHeader);

        ResponseEntity<String> response = restTemplate.exchange(
                WEBHOOK_PATH,
                HttpMethod.POST,
                new HttpEntity<>(rawBody, headers),
                String.class);

        assertInvalidSignatureResponse(response, wrongSig);
        ArgumentCaptor<byte[]> bodyCaptor = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<String> headerCaptor = ArgumentCaptor.forClass(String.class);
        verify(signatureVerifier, times(1)).verify(bodyCaptor.capture(), headerCaptor.capture());
        assertThat(bodyCaptor.getValue()).isEqualTo(rawBody);
        assertThat(headerCaptor.getValue()).isEmpty();
    }

    @Test
    void handlesEmptyHttpRequestBodyDeterministically() throws Exception {
        byte[] emptyBody = new byte[0];
        String validHeader = validSignatureHeader(emptyBody);

        ResponseEntity<String> validResponse = postWebhook(emptyBody, validHeader);
        assertInvalidEventResponse(validResponse);
        verify(signatureVerifier, times(1)).verify(emptyBody, validHeader);

        clearInvocations(signatureVerifier);
        long timestamp = FIXED_NOW.getEpochSecond();
        String badSig = computeHmacSha256Hex("wrong-secret", timestamp, emptyBody);
        String badHeader = "t=" + timestamp + ",v1=" + badSig;

        ResponseEntity<String> invalidResponse = postWebhook(emptyBody, badHeader);
        assertInvalidSignatureResponse(invalidResponse, badSig);
        verify(signatureVerifier, times(1)).verify(emptyBody, badHeader);
    }

    @Test
    void keepsExistingActuatorHealthPublicAndProtectedRoutesAuthenticated() throws Exception {
        ResponseEntity<String> healthResponse = restTemplate.getForEntity("/actuator/health", String.class);
        assertThat(healthResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(healthResponse.getBody()).contains("\"status\":\"UP\"");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> ordersResponse = restTemplate.exchange(
                "/api/orders",
                HttpMethod.POST,
                new HttpEntity<>("{}", headers),
                String.class);
        assertThat(ordersResponse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(objectMapper.readTree(ordersResponse.getBody()).get("code").asText())
                .isEqualTo("UNAUTHORIZED");
    }

    private ResponseEntity<String> postWebhook(byte[] rawBody, String signatureHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (signatureHeader != null) {
            headers.set(STRIPE_SIGNATURE_HEADER, signatureHeader);
        }
        return restTemplate.exchange(
                WEBHOOK_PATH,
                HttpMethod.POST,
                new HttpEntity<>(rawBody, headers),
                String.class);
    }

    private void assertInvalidSignatureResponse(ResponseEntity<String> response, String sensitiveSignature)
            throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getHeaders().getContentType()).isNotNull();
        assertThat(response.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        String body = response.getBody();
        assertThat(body)
                .isNotNull()
                .doesNotContain(TEST_WEBHOOK_SECRET);
        if (sensitiveSignature != null && !sensitiveSignature.isBlank()) {
            assertThat(body).doesNotContain(sensitiveSignature);
        }
        JsonNode json = objectMapper.readTree(body);
        assertThat(json.get("status").asInt()).isEqualTo(401);
        assertThat(json.get("error").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(json.get("code").asText()).isEqualTo("INVALID_WEBHOOK_SIGNATURE");
        assertThat(json.get("message").asText()).isEqualTo("Invalid webhook signature.");
        assertThat(json.get("path").asText()).isEqualTo(WEBHOOK_PATH);
        assertThat(json.get("details").isEmpty()).isTrue();
    }

    private void assertInvalidEventResponse(ResponseEntity<String> response) throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getHeaders().getContentType()).isNotNull();
        assertThat(response.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        String body = response.getBody();
        assertThat(body)
                .isNotNull()
                .doesNotContain(TEST_WEBHOOK_SECRET);
        JsonNode json = objectMapper.readTree(body);
        assertThat(json.get("status").asInt()).isEqualTo(400);
        assertThat(json.get("error").asText()).isEqualTo("BAD_REQUEST");
        assertThat(json.get("code").asText()).isEqualTo("INVALID_WEBHOOK_EVENT");
        assertThat(json.get("message").asText()).isEqualTo("Invalid webhook event payload.");
        assertThat(json.get("path").asText()).isEqualTo(WEBHOOK_PATH);
        assertThat(json.get("details").isEmpty()).isTrue();
    }

    private void assertNotImplementedBoundary(ResponseEntity<String> response) throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_IMPLEMENTED);
        assertThat(response.getHeaders().getContentType()).isNotNull();
        assertThat(response.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        String body = response.getBody();
        assertThat(body)
                .isNotNull()
                .doesNotContain(TEST_WEBHOOK_SECRET);
        JsonNode json = objectMapper.readTree(body);
        assertThat(json.get("status").asInt()).isEqualTo(501);
        assertThat(json.get("error").asText()).isEqualTo("NOT_IMPLEMENTED");
        assertThat(json.get("code").asText()).isEqualTo("WEBHOOK_PROCESSING_NOT_IMPLEMENTED");
        assertThat(json.get("message").asText()).isEqualTo("Webhook processing is not implemented yet.");
        assertThat(json.get("path").asText()).isEqualTo(WEBHOOK_PATH);
        assertThat(json.get("details").isEmpty()).isTrue();
    }

    private String validSignatureHeader(byte[] rawBody) {
        long timestamp = FIXED_NOW.getEpochSecond();
        return "t=" + timestamp + ",v1=" + computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, rawBody);
    }

    private String computeHmacSha256Hex(String secret, long timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to compute test HMAC-SHA256 signature.", exception);
        }
    }
}
