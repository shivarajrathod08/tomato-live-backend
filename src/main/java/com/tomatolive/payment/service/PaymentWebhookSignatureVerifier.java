package com.tomatolive.payment.service;

import com.tomatolive.shared.config.PaymentProperties;
import com.tomatolive.shared.exception.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class PaymentWebhookSignatureVerifier {

    private static final String HMAC_SHA256_ALGORITHM = "HmacSHA256";
    private static final String INVALID_SIGNATURE_CODE = "INVALID_WEBHOOK_SIGNATURE";
    private static final String INVALID_SIGNATURE_MESSAGE = "Invalid webhook signature.";
    private static final String TIMESTAMP_PREFIX = "t";
    private static final String SIGNATURE_V1_PREFIX = "v1";
    private static final int EXPECTED_HEX_SIGNATURE_LENGTH = 64;

    private final SecretKeySpec secretKey;
    private final long toleranceSeconds;
    private final Clock clock;

    public PaymentWebhookSignatureVerifier(PaymentProperties paymentProperties, Clock clock) {
        this.secretKey = new SecretKeySpec(
                paymentProperties.webhookSecret().getBytes(StandardCharsets.UTF_8),
                HMAC_SHA256_ALGORITHM);
        this.toleranceSeconds = paymentProperties.webhookToleranceSeconds();
        this.clock = clock;
    }

    public void verify(byte[] rawBody, String signatureHeader) {
        if (rawBody == null || signatureHeader == null || signatureHeader.isBlank()) {
            throw invalidSignature();
        }

        ParsedSignatureHeader parsed = parseHeader(signatureHeader);
        long nowEpochSeconds = Instant.now(clock).getEpochSecond();
        if (isOutsideTolerance(nowEpochSeconds, parsed.timestamp())) {
            throw invalidSignature();
        }

        byte[] expectedSignature = computeHmacSha256(parsed.timestamp(), rawBody);
        boolean matched = false;
        for (byte[] candidate : parsed.signatures()) {
            if (MessageDigest.isEqual(expectedSignature, candidate)) {
                matched = true;
            }
        }
        if (!matched) {
            throw invalidSignature();
        }
    }

    private ParsedSignatureHeader parseHeader(String signatureHeader) {
        Long timestamp = null;
        List<byte[]> signatures = new ArrayList<>();
        Set<String> seenSignatures = new HashSet<>();

        for (String part : signatureHeader.split(",", -1)) {
            if (part.isEmpty() || hasWhitespace(part)) {
                throw invalidSignature();
            }
            int separatorIndex = part.indexOf('=');
            if (separatorIndex <= 0
                    || separatorIndex == part.length() - 1
                    || separatorIndex != part.lastIndexOf('=')) {
                throw invalidSignature();
            }
            String key = part.substring(0, separatorIndex);
            String value = part.substring(separatorIndex + 1);

            if (TIMESTAMP_PREFIX.equals(key)) {
                if (timestamp != null) {
                    throw invalidSignature();
                }
                timestamp = parseTimestamp(value);
            } else if (SIGNATURE_V1_PREFIX.equals(key)) {
                byte[] decoded = parseHexSignature(value);
                if (!seenSignatures.add(value)) {
                    throw invalidSignature();
                }
                signatures.add(decoded);
            } else {
                throw invalidSignature();
            }
        }

        if (timestamp == null || signatures.isEmpty()) {
            throw invalidSignature();
        }
        return new ParsedSignatureHeader(timestamp, signatures);
    }

    private boolean hasWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isWhitespace(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private long parseTimestamp(String value) {
        if (value.isEmpty()) {
            throw invalidSignature();
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < '0' || ch > '9') {
                throw invalidSignature();
            }
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException exception) {
            throw invalidSignature();
        }
    }

    private byte[] parseHexSignature(String value) {
        if (value.length() != EXPECTED_HEX_SIGNATURE_LENGTH) {
            throw invalidSignature();
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            boolean isLowerHex = (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f');
            if (!isLowerHex) {
                throw invalidSignature();
            }
        }
        return HexFormat.of().parseHex(value);
    }

    private boolean isOutsideTolerance(long nowEpochSeconds, long timestamp) {
        try {
            long difference = Math.subtractExact(nowEpochSeconds, timestamp);
            if (difference == Long.MIN_VALUE) {
                return true;
            }
            return Math.abs(difference) > toleranceSeconds;
        } catch (ArithmeticException exception) {
            return true;
        }
    }

    private byte[] computeHmacSha256(long timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256_ALGORITHM);
            mac.init(secretKey);
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(rawBody);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Failed to compute webhook HMAC-SHA256 signature.");
        }
    }

    private ApiException invalidSignature() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                INVALID_SIGNATURE_CODE,
                INVALID_SIGNATURE_MESSAGE);
    }

    private record ParsedSignatureHeader(long timestamp, List<byte[]> signatures) {
    }
}
