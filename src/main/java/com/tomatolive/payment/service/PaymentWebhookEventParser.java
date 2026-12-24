package com.tomatolive.payment.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.payment.dto.VerifiedPaymentEvent;
import com.tomatolive.shared.exception.ApiException;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class PaymentWebhookEventParser {

    private static final String INVALID_EVENT_CODE = "INVALID_WEBHOOK_EVENT";
    private static final String INVALID_EVENT_MESSAGE = "Invalid webhook event payload.";
    private static final int MAX_IDENTIFIER_LENGTH = 255;
    private static final int MAX_AMOUNT_SCALE = 2;
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("9999999999.99");
    private static final int CURRENCY_LENGTH = 3;
    private static final Set<String> SUPPORTED_EVENT_TYPES = Set.of("payment.succeeded", "payment.failed");

    private final ObjectMapper objectMapper;

    public PaymentWebhookEventParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper.copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    public VerifiedPaymentEvent parse(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            throw invalidEvent();
        }

        JsonNode root = readObject(rawBody);
        String eventId = requireNonBlankString(root, "eventId", MAX_IDENTIFIER_LENGTH);
        String eventType = requireSupportedEventType(root);
        UUID orderId = requireOrderId(root);
        String providerReference = requireNonBlankString(root, "providerReference", MAX_IDENTIFIER_LENGTH);
        BigDecimal amount = requireAmount(root);
        String currency = requireCurrency(root);

        return new VerifiedPaymentEvent(eventId, eventType, orderId, providerReference, amount, currency);
    }

    private JsonNode readObject(byte[] rawBody) {
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            if (root == null || !root.isObject()) {
                throw invalidEvent();
            }
            return root;
        } catch (IOException exception) {
            throw invalidEvent();
        }
    }

    private String requireNonBlankString(JsonNode root, String fieldName, int maxLength) {
        String value = requireText(root, fieldName);
        if (value.isBlank() || value.length() > maxLength) {
            throw invalidEvent();
        }
        return value;
    }

    private String requireSupportedEventType(JsonNode root) {
        String eventType = requireText(root, "eventType");
        if (!SUPPORTED_EVENT_TYPES.contains(eventType)) {
            throw invalidEvent();
        }
        return eventType;
    }

    private UUID requireOrderId(JsonNode root) {
        String rawOrderId = requireText(root, "orderId");
        try {
            return UUID.fromString(rawOrderId);
        } catch (IllegalArgumentException exception) {
            throw invalidEvent();
        }
    }

    private BigDecimal requireAmount(JsonNode root) {
        JsonNode amountNode = root.get("amount");
        if (amountNode == null || !amountNode.isNumber()) {
            throw invalidEvent();
        }
        BigDecimal amount = amountNode.decimalValue();
        if (amount.compareTo(BigDecimal.ZERO) < 0
                || amount.compareTo(MAX_AMOUNT) > 0
                || amount.scale() > MAX_AMOUNT_SCALE) {
            throw invalidEvent();
        }
        return amount.setScale(MAX_AMOUNT_SCALE, RoundingMode.UNNECESSARY);
    }

    private String requireCurrency(JsonNode root) {
        String currency = requireText(root, "currency");
        if (currency.length() != CURRENCY_LENGTH) {
            throw invalidEvent();
        }
        for (int i = 0; i < currency.length(); i++) {
            char ch = currency.charAt(i);
            if (ch < 'A' || ch > 'Z') {
                throw invalidEvent();
            }
        }
        return currency;
    }

    private String requireText(JsonNode root, String fieldName) {
        JsonNode node = root.get(fieldName);
        if (node == null || !node.isTextual()) {
            throw invalidEvent();
        }
        return node.textValue();
    }

    private ApiException invalidEvent() {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                INVALID_EVENT_CODE,
                INVALID_EVENT_MESSAGE);
    }
}
