package com.tomatolive.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.payment.dto.VerifiedPaymentEvent;
import com.tomatolive.payment.service.PaymentWebhookEventParser;
import com.tomatolive.shared.exception.ApiException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

class PaymentWebhookEventParserTest {

    private static final UUID ORDER_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private final PaymentWebhookEventParser parser = new PaymentWebhookEventParser(new ObjectMapper());

    @Test
    void parsesValidPaymentSucceededEvent() {
        byte[] rawBody = validPayload("evt_123", "payment.succeeded", ORDER_ID.toString(), "pay_ref_123", "448.25", "INR")
                .getBytes(StandardCharsets.UTF_8);

        VerifiedPaymentEvent event = parser.parse(rawBody);

        assertThat(event.eventId()).isEqualTo("evt_123");
        assertThat(event.eventType()).isEqualTo("payment.succeeded");
        assertThat(event.orderId()).isEqualTo(ORDER_ID);
        assertThat(event.providerReference()).isEqualTo("pay_ref_123");
        assertThat(event.amount()).isEqualByComparingTo("448.25");
        assertThat(event.currency()).isEqualTo("INR");
    }

    @Test
    void parsesValidPaymentFailedEvent() {
        byte[] rawBody = validPayload("evt_fail_1", "payment.failed", ORDER_ID.toString(), "pay_ref_999", "0.00", "USD")
                .getBytes(StandardCharsets.UTF_8);

        VerifiedPaymentEvent event = parser.parse(rawBody);

        assertThat(event.eventId()).isEqualTo("evt_fail_1");
        assertThat(event.eventType()).isEqualTo("payment.failed");
        assertThat(event.orderId()).isEqualTo(ORDER_ID);
        assertThat(event.providerReference()).isEqualTo("pay_ref_999");
        assertThat(event.amount()).isEqualByComparingTo("0.00");
        assertThat(event.currency()).isEqualTo("USD");
    }

    @Test
    void rejectsMissingAndBlankEventId() {
        assertInvalidEvent("""
                {"eventType":"payment.succeeded","orderId":"%s","providerReference":"pay_1","amount":10.00,"currency":"INR"}
                """.formatted(ORDER_ID), "pay_1");
        assertInvalidEvent(validPayload("   ", "payment.succeeded", ORDER_ID.toString(), "pay_1", "10.00", "INR"), "pay_1");
        assertInvalidEvent(
                validPayload("e".repeat(256), "payment.succeeded", ORDER_ID.toString(), "pay_1", "10.00", "INR"),
                "pay_1");
    }

    @Test
    void rejectsMissingAndUnsupportedEventType() {
        assertInvalidEvent("""
                {"eventId":"evt_1","orderId":"%s","providerReference":"pay_1","amount":10.00,"currency":"INR"}
                """.formatted(ORDER_ID), "evt_1");
        assertInvalidEvent(
                validPayload("evt_1", "payment.refunded", ORDER_ID.toString(), "pay_1", "10.00", "INR"),
                "payment.refunded");
    }

    @Test
    void rejectsMissingAndBlankProviderReference() {
        assertInvalidEvent("""
                {"eventId":"evt_1","eventType":"payment.succeeded","orderId":"%s","amount":10.00,"currency":"INR"}
                """.formatted(ORDER_ID), "evt_1");
        assertInvalidEvent(
                validPayload("evt_1", "payment.succeeded", ORDER_ID.toString(), "   ", "10.00", "INR"),
                "evt_1");
    }

    @Test
    void rejectsMissingAndMalformedOrderId() {
        assertInvalidEvent("""
                {"eventId":"evt_1","eventType":"payment.succeeded","providerReference":"pay_1","amount":10.00,"currency":"INR"}
                """, "evt_1");
        assertInvalidEvent(
                validPayload("evt_1", "payment.succeeded", "not-a-uuid", "pay_1", "10.00", "INR"),
                "not-a-uuid");
    }

    @Test
    void rejectsMissingAndInvalidAmount() {
        assertInvalidEvent("""
                {"eventId":"evt_1","eventType":"payment.succeeded","orderId":"%s","providerReference":"pay_1","currency":"INR"}
                """.formatted(ORDER_ID), "evt_1");
        assertInvalidEvent(
                validPayload("evt_1", "payment.succeeded", ORDER_ID.toString(), "pay_1", "-0.01", "INR"),
                "evt_1");
        assertInvalidEvent(
                validPayload("evt_1", "payment.succeeded", ORDER_ID.toString(), "pay_1", "10.123", "INR"),
                "10.123");
        assertInvalidEvent(
                validPayload("evt_1", "payment.succeeded", ORDER_ID.toString(), "pay_1", "10000000000.00", "INR"),
                "10000000000.00");
        assertInvalidEvent(
                validPayload("evt_1", "payment.succeeded", ORDER_ID.toString(), "pay_1", "\"10.00\"", "INR"),
                "evt_1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"inr", "IN", "IN1", "   "})
    void rejectsInvalidCurrency(String currency) {
        assertInvalidEvent(
                validPayload("evt_1", "payment.succeeded", ORDER_ID.toString(), "pay_1", "10.00", currency),
                "evt_1");
    }

    @Test
    void rejectsInvalidJsonEmptyNullArrayAndPrimitiveBodies() {
        String sentinel = "sensitive-body-marker";
        assertInvalidEvent("{invalid-" + sentinel, sentinel);
        assertInvalidEvent("", null);
        assertInvalidEvent("null", null);
        assertInvalidEvent("[{\"eventId\":\"evt_1\"}]", "evt_1");
        assertInvalidEvent("12345", "12345");
        assertInvalidBytes(null, null);
    }

    @Test
    void rejectsWrongJsonFieldTypes() {
        assertInvalidEvent("""
                {"eventId":123,"eventType":"payment.succeeded","orderId":"%s","providerReference":"pay_1","amount":10.00,"currency":"INR"}
                """.formatted(ORDER_ID), "pay_1");
        assertInvalidEvent("""
                {"eventId":"evt_1","eventType":"payment.succeeded","orderId":42,"providerReference":"pay_1","amount":10.00,"currency":"INR"}
                """, "evt_1");
        assertInvalidEvent("""
                {"eventId":"evt_1","eventType":"payment.succeeded","orderId":"%s","providerReference":true,"amount":10.00,"currency":"INR"}
                """.formatted(ORDER_ID), "evt_1");
        assertInvalidEvent("""
                {"eventId":"evt_1","eventType":"payment.succeeded","orderId":"%s","providerReference":"pay_1","amount":10.00,"currency":123}
                """.formatted(ORDER_ID), "evt_1");
    }

    @Test
    void rejectsDuplicateJsonFields() {
        String duplicateFieldJson = """
                {"eventId":"evt_1","eventId":"evt_2","eventType":"payment.succeeded","orderId":"%s","providerReference":"pay_1","amount":10.00,"currency":"INR"}
                """.formatted(ORDER_ID);

        assertInvalidEvent(duplicateFieldJson, "evt_2");
    }

    @Test
    void ignoresUnknownFieldsAndSupportsUtf8MultibyteText() {
        byte[] rawBody = """
                {"eventId":"evt_café_1","eventType":"payment.succeeded","orderId":"%s","providerReference":"pay_🍕_1","amount":250.50,"currency":"INR","extraField":"Crème Brûlée 🍕"}
                """.formatted(ORDER_ID).getBytes(StandardCharsets.UTF_8);

        VerifiedPaymentEvent event = parser.parse(rawBody);

        assertThat(event.eventId()).isEqualTo("evt_café_1");
        assertThat(event.providerReference()).isEqualTo("pay_🍕_1");
        assertThat(event.amount()).isEqualByComparingTo(new BigDecimal("250.50"));
    }

    @Test
    void doesNotMutateSuppliedRawByteArray() {
        byte[] rawBody = validPayload("evt_immutable", "payment.succeeded", ORDER_ID.toString(), "pay_1", "10.00", "INR")
                .getBytes(StandardCharsets.UTF_8);
        byte[] snapshot = Arrays.copyOf(rawBody, rawBody.length);

        parser.parse(rawBody);

        assertThat(rawBody).isEqualTo(snapshot);
    }

    private void assertInvalidEvent(String jsonBody, String sensitiveMarker) {
        assertInvalidBytes(jsonBody.getBytes(StandardCharsets.UTF_8), sensitiveMarker);
    }

    private void assertInvalidBytes(byte[] rawBody, String sensitiveMarker) {
        assertThatThrownBy(() -> parser.parse(rawBody))
                .isInstanceOf(ApiException.class)
                .satisfies(error -> {
                    ApiException apiException = (ApiException) error;
                    assertThat(apiException.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(apiException.getCode()).isEqualTo("INVALID_WEBHOOK_EVENT");
                    assertThat(apiException.getMessage()).isEqualTo("Invalid webhook event payload.");
                    if (sensitiveMarker != null && !sensitiveMarker.isBlank()) {
                        assertThat(apiException.getMessage()).doesNotContain(sensitiveMarker);
                    }
                });
    }

    private String validPayload(
            String eventId,
            String eventType,
            String orderId,
            String providerReference,
            String amountLiteral,
            String currency) {
        return """
                {"eventId":"%s","eventType":"%s","orderId":"%s","providerReference":"%s","amount":%s,"currency":"%s"}
                """.formatted(eventId, eventType, orderId, providerReference, amountLiteral, currency);
    }
}
