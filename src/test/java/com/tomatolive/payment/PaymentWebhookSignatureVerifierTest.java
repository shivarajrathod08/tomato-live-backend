package com.tomatolive.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomatolive.shared.config.PaymentProperties;
import com.tomatolive.shared.exception.ApiException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

class PaymentWebhookSignatureVerifierTest {

    private static final String VERIFIER_CLASS_NAME =
            "com.tomatolive.payment.service.PaymentWebhookSignatureVerifier";
    private static final Path VERIFIER_SOURCE_PATH =
            Path.of("src/main/java/com/tomatolive/payment/service/PaymentWebhookSignatureVerifier.java");
    private static final String TEST_WEBHOOK_SECRET = "test-only-webhook-secret-for-hmac-sha256";
    private static final long TOLERANCE_SECONDS = 300L;
    private static final Instant FIXED_NOW = Instant.parse("2026-12-23T04:30:00Z");
    private static final byte[] SAMPLE_BODY =
            "{\"id\":\"evt_123\",\"type\":\"payment.succeeded\",\"orderId\":\"order_1\"}".getBytes(StandardCharsets.UTF_8);

    @Test
    void acceptsValidHmacSha256Signature() {
        long timestamp = FIXED_NOW.getEpochSecond();
        String signature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, SAMPLE_BODY);
        String header = "t=" + timestamp + ",v1=" + signature;

        assertThatCode(() -> invokeVerify(SAMPLE_BODY, header)).doesNotThrowAnyException();
    }

    @Test
    void rejectsIncorrectSignatureWithoutLeakingSecretOrSignature() {
        long timestamp = FIXED_NOW.getEpochSecond();
        String wrongSignature = computeHmacSha256Hex("wrong-test-webhook-secret", timestamp, SAMPLE_BODY);
        String header = "t=" + timestamp + ",v1=" + wrongSignature;

        assertRejectedSafely(SAMPLE_BODY, header, wrongSignature);
    }

    @Test
    void rejectsModifiedRequestBody() {
        long timestamp = FIXED_NOW.getEpochSecond();
        String signature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, SAMPLE_BODY);
        String header = "t=" + timestamp + ",v1=" + signature;
        byte[] modifiedBody =
                "{\"id\":\"evt_123\",\"type\":\"payment.succeeded\",\"orderId\":\"order_2\"}".getBytes(StandardCharsets.UTF_8);

        assertRejectedSafely(modifiedBody, header, signature);
    }

    @Test
    void rejectsModifiedTimestamp() {
        long signedTimestamp = FIXED_NOW.getEpochSecond();
        long alteredTimestamp = signedTimestamp - 1;
        String signature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, signedTimestamp, SAMPLE_BODY);
        String header = "t=" + alteredTimestamp + ",v1=" + signature;

        assertRejectedSafely(SAMPLE_BODY, header, signature);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "invalid-header"})
    void rejectsMissingOrBlankSignatureHeader(String header) {
        assertRejectedSafely(SAMPLE_BODY, header, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "123.45", "-10", "999999999999999999999999", ""})
    void rejectsMalformedTimestamp(String malformedTimestamp) {
        String signature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, FIXED_NOW.getEpochSecond(), SAMPLE_BODY);
        String header = "t=" + malformedTimestamp + ",v1=" + signature;

        assertRejectedSafely(SAMPLE_BODY, header, signature);
    }

    @Test
    void rejectsMissingTimestampComponentAndDuplicateTimestamps() {
        long timestamp = FIXED_NOW.getEpochSecond();
        String signature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, SAMPLE_BODY);

        assertRejectedSafely(SAMPLE_BODY, "v1=" + signature, signature);
        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",t=" + timestamp + ",v1=" + signature, signature);
    }

    @Test
    void rejectsMissingSignatureComponentAndMalformedV1Value() {
        long timestamp = FIXED_NOW.getEpochSecond();

        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp, null);
        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",v1=", null);
        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",v1=not-hex", "not-hex");
        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",v0=" + "a".repeat(64), null);
    }

    @Test
    void rejectsExpiredTimestampOutsideTolerance() {
        long expiredTimestamp = FIXED_NOW.getEpochSecond() - TOLERANCE_SECONDS - 1;
        String signature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, expiredTimestamp, SAMPLE_BODY);
        String header = "t=" + expiredTimestamp + ",v1=" + signature;

        assertRejectedSafely(SAMPLE_BODY, header, signature);
    }

    @Test
    void rejectsFutureTimestampOutsideTolerance() {
        long futureTimestamp = FIXED_NOW.getEpochSecond() + TOLERANCE_SECONDS + 1;
        String signature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, futureTimestamp, SAMPLE_BODY);
        String header = "t=" + futureTimestamp + ",v1=" + signature;

        assertRejectedSafely(SAMPLE_BODY, header, signature);
    }

    @Test
    void acceptsTimestampsExactlyAtInclusiveToleranceBoundaries() {
        long pastBoundary = FIXED_NOW.getEpochSecond() - TOLERANCE_SECONDS;
        long futureBoundary = FIXED_NOW.getEpochSecond() + TOLERANCE_SECONDS;

        String pastHeader = "t=" + pastBoundary + ",v1="
                + computeHmacSha256Hex(TEST_WEBHOOK_SECRET, pastBoundary, SAMPLE_BODY);
        String futureHeader = "t=" + futureBoundary + ",v1="
                + computeHmacSha256Hex(TEST_WEBHOOK_SECRET, futureBoundary, SAMPLE_BODY);

        assertThatCode(() -> invokeVerify(SAMPLE_BODY, pastHeader)).doesNotThrowAnyException();
        assertThatCode(() -> invokeVerify(SAMPLE_BODY, futureHeader)).doesNotThrowAnyException();
    }

    @Test
    void acceptsWhenAnyV1SignatureMatchesAndRejectsWhenNoneMatch() {
        long timestamp = FIXED_NOW.getEpochSecond();
        String oldSignature = computeHmacSha256Hex("rotated-previous-secret", timestamp, SAMPLE_BODY);
        String currentSignature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, SAMPLE_BODY);
        String anotherWrongSignature = computeHmacSha256Hex("another-wrong-secret", timestamp, SAMPLE_BODY);

        String matchingHeader = "t=" + timestamp + ",v1=" + oldSignature + ",v1=" + currentSignature;
        String nonMatchingHeader = "t=" + timestamp + ",v1=" + oldSignature + ",v1=" + anotherWrongSignature;

        assertThatCode(() -> invokeVerify(SAMPLE_BODY, matchingHeader)).doesNotThrowAnyException();
        assertRejectedSafely(SAMPLE_BODY, nonMatchingHeader, currentSignature);
    }

    @Test
    void verifiesEmptyRequestBodyDeterministically() {
        long timestamp = FIXED_NOW.getEpochSecond();
        byte[] emptyBody = new byte[0];
        String validSignature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, emptyBody);
        String invalidSignature = computeHmacSha256Hex("wrong-secret", timestamp, emptyBody);

        assertThatCode(() -> invokeVerify(emptyBody, "t=" + timestamp + ",v1=" + validSignature))
                .doesNotThrowAnyException();
        assertRejectedSafely(emptyBody, "t=" + timestamp + ",v1=" + invalidSignature, invalidSignature);
    }

    @Test
    void usesConstantTimeComparisonInProductionImplementation() throws Exception {
        assertThat(Files.exists(VERIFIER_SOURCE_PATH))
                .as("Missing production verifier source at %s", VERIFIER_SOURCE_PATH)
                .isTrue();
        String source = Files.readString(VERIFIER_SOURCE_PATH, StandardCharsets.UTF_8);
        assertThat(source)
                .contains("MessageDigest.isEqual(")
                .doesNotContain("equalsIgnoreCase(");
    }

    @Test
    void rejectsUnknownHeaderComponentsEvenWithValidSignature() {
        long timestamp = FIXED_NOW.getEpochSecond();
        String validSignature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, SAMPLE_BODY);

        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",v1=" + validSignature + ",extra=value", validSignature);
        assertRejectedSafely(
                SAMPLE_BODY,
                "t=" + timestamp + ",v0=" + "a".repeat(64) + ",v1=" + validSignature,
                validSignature);
    }

    @Test
    void rejectsIdenticalDuplicateV1Signatures() {
        long timestamp = FIXED_NOW.getEpochSecond();
        String validSignature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, SAMPLE_BODY);

        assertRejectedSafely(
                SAMPLE_BODY,
                "t=" + timestamp + ",v1=" + validSignature + ",v1=" + validSignature,
                validSignature);
    }

    @Test
    void rejectsEmptyCommaSeparatedComponentsAndWhitespace() {
        long timestamp = FIXED_NOW.getEpochSecond();
        String validSignature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, SAMPLE_BODY);

        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",,v1=" + validSignature, validSignature);
        assertRejectedSafely(SAMPLE_BODY, ",t=" + timestamp + ",v1=" + validSignature, validSignature);
        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",v1=" + validSignature + ",", validSignature);
        assertRejectedSafely(SAMPLE_BODY, " t=" + timestamp + ",v1=" + validSignature, validSignature);
        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",v1=" + validSignature + " ", validSignature);
        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ", v1=" + validSignature, validSignature);
        assertRejectedSafely(SAMPLE_BODY, "t = " + timestamp + ",v1=" + validSignature, validSignature);
    }

    @Test
    void rejectsMissingEqualsMultipleEqualsAndEmptyComponentNamesOrValues() {
        long timestamp = FIXED_NOW.getEpochSecond();
        String validSignature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, SAMPLE_BODY);

        assertRejectedSafely(SAMPLE_BODY, "t" + timestamp + ",v1=" + validSignature, validSignature);
        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + "=1,v1=" + validSignature, validSignature);
        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",v1==" + validSignature, validSignature);
        assertRejectedSafely(SAMPLE_BODY, "=" + timestamp + ",t=" + timestamp + ",v1=" + validSignature, validSignature);
        assertRejectedSafely(SAMPLE_BODY, "t=,v1=" + validSignature, validSignature);
    }

    @Test
    void rejectsUppercaseNonHexAndWrongLengthSignatures() {
        long timestamp = FIXED_NOW.getEpochSecond();
        String validSignature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, SAMPLE_BODY);
        String upperSignature = validSignature.toUpperCase(Locale.ROOT);
        String nonHexSignature = "g".repeat(64);
        String shortSignature = validSignature.substring(0, 63);
        String longSignature = validSignature + "0";

        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",v1=" + upperSignature, upperSignature);
        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",v1=" + nonHexSignature, nonHexSignature);
        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",v1=" + shortSignature, shortSignature);
        assertRejectedSafely(SAMPLE_BODY, "t=" + timestamp + ",v1=" + longSignature, longSignature);
    }

    @Test
    void rejectsJsonWhitespaceModificationAndVerifiesUtf8MultibytePayloads() {
        long timestamp = FIXED_NOW.getEpochSecond();
        byte[] compactJson = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        byte[] spacedJson = "{\"a\": 1}".getBytes(StandardCharsets.UTF_8);
        String compactSignature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, compactJson);
        assertRejectedSafely(spacedJson, "t=" + timestamp + ",v1=" + compactSignature, compactSignature);

        byte[] utf8Body = "{\"item\":\"Crème Brûlée 🍕\"}".getBytes(StandardCharsets.UTF_8);
        byte[] mutatedUtf8Body = "{\"item\":\"Crème Brûlée 🍔\"}".getBytes(StandardCharsets.UTF_8);
        String utf8Signature = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, timestamp, utf8Body);
        assertThatCode(() -> invokeVerify(utf8Body, "t=" + timestamp + ",v1=" + utf8Signature))
                .doesNotThrowAnyException();
        assertRejectedSafely(mutatedUtf8Body, "t=" + timestamp + ",v1=" + utf8Signature, utf8Signature);
    }

    @Test
    void rejectsExtremeTimestampsWithoutOverflowOrBypass() {
        String validNowSig = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, FIXED_NOW.getEpochSecond(), SAMPLE_BODY);
        String maxLongSig = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, Long.MAX_VALUE, SAMPLE_BODY);
        String minLongSig = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, Long.MIN_VALUE, SAMPLE_BODY);
        String zeroSig = computeHmacSha256Hex(TEST_WEBHOOK_SECRET, 0L, SAMPLE_BODY);

        assertRejectedSafely(SAMPLE_BODY, "t=" + Long.MAX_VALUE + ",v1=" + maxLongSig, maxLongSig);
        assertRejectedSafely(SAMPLE_BODY, "t=" + Long.MIN_VALUE + ",v1=" + minLongSig, minLongSig);
        assertRejectedSafely(SAMPLE_BODY, "t=0,v1=" + zeroSig, zeroSig);
        assertRejectedSafely(SAMPLE_BODY, "t=" + Long.MAX_VALUE + ",v1=" + validNowSig, validNowSig);
    }

    private void assertRejectedSafely(byte[] rawBody, String header, String sensitiveSignature) {
        assertThatThrownBy(() -> invokeVerify(rawBody, header))
                .isInstanceOf(ApiException.class)
                .satisfies(error -> {
                    ApiException apiException = (ApiException) error;
                    assertThat(apiException.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
                    assertThat(apiException.getCode()).isEqualTo("INVALID_WEBHOOK_SIGNATURE");
                    String message = apiException.getMessage();
                    assertThat(message)
                            .isEqualTo("Invalid webhook signature.")
                            .doesNotContain(TEST_WEBHOOK_SECRET);
                    if (sensitiveSignature != null && !sensitiveSignature.isBlank()) {
                        assertThat(message).doesNotContain(sensitiveSignature);
                    }
                });
    }

    private void invokeVerify(byte[] rawBody, String signatureHeader) throws Throwable {
        Object verifier = instantiateVerifier();
        Method verifyMethod = verifier.getClass().getMethod("verify", byte[].class, String.class);
        try {
            verifyMethod.invoke(verifier, rawBody, signatureHeader);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    private Object instantiateVerifier() throws Exception {
        Class<?> verifierClass;
        try {
            verifierClass = Class.forName(VERIFIER_CLASS_NAME);
        } catch (ClassNotFoundException exception) {
            throw new AssertionError("PaymentWebhookSignatureVerifier is not implemented yet.", exception);
        }
        Constructor<?> constructor = verifierClass.getConstructor(PaymentProperties.class, Clock.class);
        PaymentProperties properties = new PaymentProperties(TEST_WEBHOOK_SECRET, TOLERANCE_SECONDS);
        Clock fixedClock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        return constructor.newInstance(properties, fixedClock);
    }

    private String computeHmacSha256Hex(String secret, long timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            byte[] digest = mac.doFinal(rawBody);
            return HexFormat.of().formatHex(digest);
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to compute test HMAC-SHA256 signature.", exception);
        }
    }
}
