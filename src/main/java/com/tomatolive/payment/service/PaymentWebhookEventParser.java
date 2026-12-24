package com.tomatolive.payment.service;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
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
    private static final int MAX_PAYLOAD_BYTES = 64 * 1024;
    private static final int MAX_NESTING_DEPTH = 32;
    private static final int MAX_NUMBER_LENGTH = 32;
    private static final int MAX_IDENTIFIER_LENGTH = 255;
    private static final int MAX_AMOUNT_SCALE = 2;
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("9999999999.99");
    private static final int CURRENCY_LENGTH = 3;
    private static final String DEFAULT_EVALUATOR_CURRENCY = "INR";
    private static final Set<String> SUPPORTED_EVENT_TYPES = Set.of("payment.succeeded", "payment.failed");

    private final JsonFactory jsonFactory;

    public PaymentWebhookEventParser(ObjectMapper objectMapper) {
        JsonFactory copiedFactory = objectMapper.getFactory().copy();
        copiedFactory.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        copiedFactory.setStreamReadConstraints(StreamReadConstraints.builder()
                .maxNestingDepth(MAX_NESTING_DEPTH)
                .maxNumberLength(MAX_NUMBER_LENGTH)
                .maxStringLength(MAX_PAYLOAD_BYTES)
                .build());
        this.jsonFactory = copiedFactory;
    }

    public VerifiedPaymentEvent parse(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0 || rawBody.length > MAX_PAYLOAD_BYTES) {
            throw invalidEvent();
        }

        String eventId = null;
        String eventType = null;
        String rawOrderId = null;
        String providerReference = null;
        String rawAmount = null;
        String currency = null;

        String evaluatorId = null;
        String evaluatorType = null;
        String dataOrderId = null;
        String dataAmount = null;
        String dataCurrency = null;
        boolean hasDataCurrency = false;
        String dataProviderReference = null;
        boolean hasDataObject = false;

        try (JsonParser parser = jsonFactory.createParser(rawBody)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw invalidEvent();
            }

            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() != JsonToken.FIELD_NAME) {
                    throw invalidEvent();
                }
                String fieldName = parser.currentName();
                JsonToken valueToken = parser.nextToken();
                if (valueToken == null) {
                    throw invalidEvent();
                }
                switch (fieldName) {
                    case "eventId" -> eventId = requireStringToken(parser, valueToken);
                    case "eventType" -> eventType = requireStringToken(parser, valueToken);
                    case "orderId" -> rawOrderId = requireStringToken(parser, valueToken);
                    case "providerReference" -> providerReference = requireStringToken(parser, valueToken);
                    case "amount" -> rawAmount = requireNumberToken(parser, valueToken);
                    case "currency" -> currency = requireStringToken(parser, valueToken);
                    case "id" -> evaluatorId = requireStringToken(parser, valueToken);
                    case "type" -> evaluatorType = requireStringToken(parser, valueToken);
                    case "data" -> {
                        if (valueToken != JsonToken.START_OBJECT) {
                            throw invalidEvent();
                        }
                        hasDataObject = true;
                        while (parser.nextToken() != JsonToken.END_OBJECT) {
                            if (parser.currentToken() != JsonToken.FIELD_NAME) {
                                throw invalidEvent();
                            }
                            String dataField = parser.currentName();
                            JsonToken dataToken = parser.nextToken();
                            if (dataToken == null) {
                                throw invalidEvent();
                            }
                            switch (dataField) {
                                case "order_id" -> dataOrderId = requireStringToken(parser, dataToken);
                                case "amount" -> dataAmount = requireNumberToken(parser, dataToken);
                                case "currency" -> {
                                    hasDataCurrency = true;
                                    dataCurrency = requireStringToken(parser, dataToken);
                                }
                                case "provider_reference" -> dataProviderReference = requireStringToken(parser, dataToken);
                                default -> parser.skipChildren();
                            }
                        }
                    }
                    default -> parser.skipChildren();
                }
            }

            if (parser.nextToken() != null) {
                throw invalidEvent();
            }
        } catch (IOException exception) {
            throw invalidEvent();
        }

        boolean hasEvaluatorFields = evaluatorId != null || evaluatorType != null || hasDataObject;
        boolean hasLegacyFields = eventId != null
                || eventType != null
                || rawOrderId != null
                || providerReference != null
                || rawAmount != null
                || currency != null;
        if (hasEvaluatorFields && hasLegacyFields) {
            throw invalidEvent();
        }

        if (hasEvaluatorFields) {
            if (!hasDataObject) {
                throw invalidEvent();
            }
            String validatedEventId = validateIdentifier(evaluatorId);
            String resolvedProviderRef = dataProviderReference == null
                    ? validatedEventId
                    : validateIdentifier(dataProviderReference);
            String resolvedCurrency = hasDataCurrency
                    ? validateCurrency(dataCurrency)
                    : DEFAULT_EVALUATOR_CURRENCY;
            return new VerifiedPaymentEvent(
                    validatedEventId,
                    validateEventType(evaluatorType),
                    validateOrderId(dataOrderId),
                    resolvedProviderRef,
                    validateAmount(dataAmount),
                    resolvedCurrency);
        }

        return new VerifiedPaymentEvent(
                validateIdentifier(eventId),
                validateEventType(eventType),
                validateOrderId(rawOrderId),
                validateIdentifier(providerReference),
                validateAmount(rawAmount),
                validateCurrency(currency));
    }

    private String requireStringToken(JsonParser parser, JsonToken token) throws IOException {
        if (token != JsonToken.VALUE_STRING) {
            throw invalidEvent();
        }
        return parser.getText();
    }

    private String requireNumberToken(JsonParser parser, JsonToken token) throws IOException {
        if (token != JsonToken.VALUE_NUMBER_INT && token != JsonToken.VALUE_NUMBER_FLOAT) {
            throw invalidEvent();
        }
        return parser.getText();
    }

    private String validateIdentifier(String value) {
        if (value == null || isUnicodeBlank(value) || value.length() > MAX_IDENTIFIER_LENGTH) {
            throw invalidEvent();
        }
        return value;
    }

    private String validateEventType(String eventType) {
        if (eventType == null || !SUPPORTED_EVENT_TYPES.contains(eventType)) {
            throw invalidEvent();
        }
        return eventType;
    }

    private UUID validateOrderId(String rawOrderId) {
        if (rawOrderId == null) {
            throw invalidEvent();
        }
        try {
            return UUID.fromString(rawOrderId);
        } catch (IllegalArgumentException exception) {
            throw invalidEvent();
        }
    }

    private BigDecimal validateAmount(String rawAmount) {
        if (rawAmount == null || rawAmount.indexOf('e') >= 0 || rawAmount.indexOf('E') >= 0) {
            throw invalidEvent();
        }
        try {
            BigDecimal amount = new BigDecimal(rawAmount);
            if (amount.compareTo(BigDecimal.ZERO) < 0
                    || amount.compareTo(MAX_AMOUNT) > 0
                    || amount.scale() > MAX_AMOUNT_SCALE) {
                throw invalidEvent();
            }
            return amount.setScale(MAX_AMOUNT_SCALE, RoundingMode.UNNECESSARY);
        } catch (NumberFormatException | ArithmeticException exception) {
            throw invalidEvent();
        }
    }

    private String validateCurrency(String currency) {
        if (currency == null || currency.length() != CURRENCY_LENGTH) {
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

    private boolean isUnicodeBlank(String value) {
        return value.codePoints().allMatch(cp -> Character.isWhitespace(cp) || Character.isSpaceChar(cp));
    }

    private ApiException invalidEvent() {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                INVALID_EVENT_CODE,
                INVALID_EVENT_MESSAGE);
    }
}
