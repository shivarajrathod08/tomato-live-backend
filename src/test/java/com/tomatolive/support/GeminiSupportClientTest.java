package com.tomatolive.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tomatolive.order.service.EtaCalculator.EtaEstimate;
import com.tomatolive.shared.exception.ApiException;
import com.tomatolive.support.config.SupportAiProperties;
import com.tomatolive.support.dto.DelayReason;
import com.tomatolive.support.repository.SupportFacts.DispatchSupportFacts;
import com.tomatolive.support.repository.SupportFacts.OrderSupportFacts;
import com.tomatolive.support.repository.SupportFacts.RiderSupportFacts;
import com.tomatolive.support.service.DelayClassifier.DelayClassification;
import com.tomatolive.support.service.GeminiSupportClient;
import com.tomatolive.support.tools.OrderSupportTools;
import com.tomatolive.support.tools.OrderSupportTools.RiderToolResult;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

class GeminiSupportClientTest {

    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
    private static final UUID ORDER_ID = UUID.randomUUID();
    private static final UUID CUSTOMER_ID = UUID.randomUUID();
    private static final UUID RIDER_ID = UUID.randomUUID();
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void returnsDirectModelResponseUsingConfiguredModelInRequestUrl() throws Exception {
        List<String> capturedPaths = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/models/gemini-3.5-flash-lite:generateContent", exchange -> {
            capturedPaths.add(exchange.getRequestURI().getPath());
            sendJson(exchange, 200, """
                    {"candidates":[{"content":{"role":"model","parts":[{"text":"Your order is PLACED and awaiting payment. ETA is unavailable."}]}}]}
                    """);
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            SupportAiProperties props = new SupportAiProperties("stub-key-value", baseUrl, "gemini-3.5-flash-lite", 5);
            GeminiSupportClient client = new GeminiSupportClient(buildRestClient(baseUrl, 5), props, objectMapper);
            OrderSupportTools tools = new OrderSupportTools(
                    new OrderSupportFacts(ORDER_ID, CUSTOMER_ID, "PLACED", "PENDING", NOW, NOW, 17.40, 78.50, 17.42, 78.52),
                    RiderSupportFacts.unassigned(),
                    new DispatchSupportFacts(0, 0, 0, 0, 0, null, null, null, null),
                    new DelayClassification(DelayReason.PAYMENT_PENDING, List.of("Payment pending."), 0L),
                    EtaEstimate.unavailable(),
                    NOW);

            String answer = client.answer("Where is my order?", tools);
            assertThat(answer).contains("PLACED").contains("ETA is unavailable");
            assertThat(capturedPaths).containsExactly("/v1beta/models/gemini-3.5-flash-lite:generateContent");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void executesMultiTurnGeminiToolCallsPreservingThoughtSignatureAndReturnsGroundedAnswer() throws Exception {
        List<JsonNode> capturedRequests = new CopyOnWriteArrayList<>();
        List<String> capturedApiKeys = new CopyOnWriteArrayList<>();
        AtomicInteger callIndex = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/models/gemini-3.5-flash-lite:generateContent", exchange -> {
            capturedApiKeys.add(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedRequests.add(objectMapper.readTree(body));

            int idx = callIndex.getAndIncrement();
            String reply;
            if (idx == 0) {
                reply = """
                        {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"getOrderInformation","args":{}},"thoughtSignature":"sig-turn-1"},{"functionCall":{"name":"getDelayClassificationFacts","args":{}}}]}}]}
                        """;
            } else {
                reply = """
                        {"candidates":[{"content":{"role":"model","parts":[{"text":"Your order is READY and waiting for a rider. ETA is unavailable."}]}}]}
                        """;
            }
            sendJson(exchange, 200, reply);
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            SupportAiProperties props = new SupportAiProperties("stub-key-value", baseUrl, "gemini-3.5-flash-lite", 5);
            GeminiSupportClient client = new GeminiSupportClient(buildRestClient(baseUrl, 5), props, objectMapper);

            OrderSupportTools tools = new OrderSupportTools(
                    new OrderSupportFacts(ORDER_ID, CUSTOMER_ID, "READY", "SUCCEEDED", NOW.minusSeconds(300), NOW.minusSeconds(180), 17.40, 78.50, 17.42, 78.52),
                    RiderSupportFacts.unassigned(),
                    new DispatchSupportFacts(1, 0, 0, 0, 1, "EXPIRED", NOW.minusSeconds(150), NOW.minusSeconds(120), NOW.minusSeconds(120)),
                    new DelayClassification(DelayReason.DISPATCH_RETRIES, List.of("1 offer expired."), 180L),
                    EtaEstimate.unavailable(),
                    NOW);

            String answer = client.answer("Why is my order late?", tools);

            assertThat(answer).contains("READY").contains("ETA is unavailable");
            assertThat(capturedRequests).hasSize(2);
            assertThat(capturedApiKeys).containsOnly("stub-key-value");
            assertThat(capturedRequests.get(0).path("tools").get(0).path("functionDeclarations")).hasSize(4);

            JsonNode secondContents = capturedRequests.get(1).path("contents");
            assertThat(secondContents.get(1).path("parts").get(0).path("thoughtSignature").asText())
                    .isEqualTo("sig-turn-1");
            JsonNode toolTurnParts = secondContents.get(2).path("parts");
            assertThat(toolTurnParts).hasSize(2);
            assertThat(toolTurnParts.get(0).path("functionResponse").path("name").asText())
                    .isEqualTo("getOrderInformation");
            assertThat(toolTurnParts.get(0).path("functionResponse").path("response").path("result").path("status").asText())
                    .isEqualTo("READY");
            assertThat(toolTurnParts.get(1).path("functionResponse").path("name").asText())
                    .isEqualTo("getDelayClassificationFacts");
            assertThat(toolTurnParts.get(1).path("functionResponse").path("response").path("result").path("etaAvailable").asBoolean())
                    .isFalse();
            assertThat(toolTurnParts.get(1).path("functionResponse").path("response").path("result").path("etaMinutes").isNull())
                    .isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void omitsStaleRiderCoordinatesAndMarksLocationUnavailable() {
        RiderSupportFacts staleRider = new RiderSupportFacts(
                true, RIDER_ID, "ACTIVE", NOW.minusSeconds(200), 17.41, 78.51, NOW.minusSeconds(95));
        OrderSupportTools tools = new OrderSupportTools(
                new OrderSupportFacts(ORDER_ID, CUSTOMER_ID, "PICKED_UP", "SUCCEEDED", NOW.minusSeconds(300), NOW.minusSeconds(180), 17.40, 78.50, 17.42, 78.52),
                staleRider,
                new DispatchSupportFacts(1, 0, 1, 0, 0, "ACCEPTED", NOW.minusSeconds(210), NOW.minusSeconds(180), NOW.minusSeconds(200)),
                new DelayClassification(DelayReason.RIDER_LOCATION_STALE, List.of("Location stale."), 180L),
                EtaEstimate.unavailable(),
                NOW);

        RiderToolResult result = tools.getRiderAssignmentAndLocation();
        assertThat(result.riderAssigned()).isTrue();
        assertThat(result.locationAvailable()).isFalse();
        assertThat(result.locationStale()).isTrue();
        assertThat(result.latitude()).isNull();
        assertThat(result.longitude()).isNull();
        assertThat(result.locationAgeSeconds()).isEqualTo(95L);
    }

    @Test
    void failsSafelyWhenProviderUnconfiguredErrorsOrReturnsMalformedOutput() throws Exception {
        SupportAiProperties unconfigured = new SupportAiProperties("", "https://generativelanguage.googleapis.com", "gemini-3.5-flash-lite", 15);
        assertThat(unconfigured.toString()).contains("apiKey=[REDACTED]").doesNotContain("secret");
        GeminiSupportClient disabledClient = new GeminiSupportClient(null, unconfigured, objectMapper);
        OrderSupportTools tools = new OrderSupportTools(
                new OrderSupportFacts(ORDER_ID, CUSTOMER_ID, "PLACED", "PENDING", NOW, NOW, 17.40, 78.50, 17.42, 78.52),
                RiderSupportFacts.unassigned(),
                new DispatchSupportFacts(0, 0, 0, 0, 0, null, null, null, null),
                new DelayClassification(DelayReason.PAYMENT_PENDING, List.of("Payment pending."), 0L),
                EtaEstimate.unavailable(),
                NOW);

        assertUnavailable(() -> disabledClient.answer("Where is my order?", tools));

        HttpServer errorServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        errorServer.createContext("/v1beta/models/test-model:generateContent", exchange ->
                sendJson(exchange, 500, "{\"error\":\"internal provider secret\"}"));
        errorServer.start();
        try {
            String baseUrl = "http://127.0.0.1:" + errorServer.getAddress().getPort();
            SupportAiProperties props = new SupportAiProperties("stub-key-value", baseUrl, "test-model", 2);
            GeminiSupportClient client = new GeminiSupportClient(buildRestClient(baseUrl, 2), props, objectMapper);
            assertUnavailable(() -> client.answer("Where is my order?", tools));
        } finally {
            errorServer.stop(0);
        }

        HttpServer badJsonServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        badJsonServer.createContext("/v1beta/models/test-model:generateContent", exchange ->
                sendJson(exchange, 200, "{\"candidates\":[]}"));
        badJsonServer.start();
        try {
            String baseUrl = "http://127.0.0.1:" + badJsonServer.getAddress().getPort();
            SupportAiProperties props = new SupportAiProperties("stub-key-value", baseUrl, "test-model", 2);
            GeminiSupportClient client = new GeminiSupportClient(buildRestClient(baseUrl, 2), props, objectMapper);
            assertUnavailable(() -> client.answer("Where is my order?", tools));
        } finally {
            badJsonServer.stop(0);
        }
    }

    @Test
    void failsSafelyOnProviderTimeout() throws Exception {
        HttpServer slowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowServer.createContext("/v1beta/models/test-model:generateContent", exchange -> {
            try {
                Thread.sleep(2500);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            sendJson(exchange, 200, "{\"candidates\":[]}");
        });
        slowServer.start();
        try {
            String baseUrl = "http://127.0.0.1:" + slowServer.getAddress().getPort();
            SupportAiProperties props = new SupportAiProperties("stub-key-value", baseUrl, "test-model", 1);
            GeminiSupportClient client = new GeminiSupportClient(buildRestClient(baseUrl, 1), props, objectMapper);
            OrderSupportTools tools = new OrderSupportTools(
                    new OrderSupportFacts(ORDER_ID, CUSTOMER_ID, "PLACED", "PENDING", NOW, NOW, 17.40, 78.50, 17.42, 78.52),
                    RiderSupportFacts.unassigned(),
                    new DispatchSupportFacts(0, 0, 0, 0, 0, null, null, null, null),
                    new DelayClassification(DelayReason.PAYMENT_PENDING, List.of("Payment pending."), 0L),
                    EtaEstimate.unavailable(),
                    NOW);
            assertUnavailable(() -> client.answer("Where is my order?", tools));
        } finally {
            slowServer.stop(0);
        }
    }

    @Test
    void passesDeterministicBackendEtaAndStraightLineDisclosureInstructionToGemini() throws Exception {
        List<JsonNode> capturedRequests = new CopyOnWriteArrayList<>();
        AtomicInteger callIndex = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1beta/models/gemini-3.5-flash-lite:generateContent", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedRequests.add(objectMapper.readTree(body));
            int idx = callIndex.getAndIncrement();
            String reply = idx == 0
                    ? """
                            {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"getDelayClassificationFacts","args":{}}}]}}]}
                            """
                    : """
                            {"candidates":[{"content":{"role":"model","parts":[{"text":"Estimated ETA is 8 minutes based on straight-line distance."}]}}]}
                            """;
            sendJson(exchange, 200, reply);
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            SupportAiProperties props = new SupportAiProperties("stub-key-value", baseUrl, "gemini-3.5-flash-lite", 5);
            GeminiSupportClient client = new GeminiSupportClient(buildRestClient(baseUrl, 5), props, objectMapper);
            OrderSupportTools tools = new OrderSupportTools(
                    new OrderSupportFacts(ORDER_ID, CUSTOMER_ID, "PICKED_UP", "SUCCEEDED", NOW.minusSeconds(300), NOW.minusSeconds(120), 17.40, 78.50, 17.42, 78.52),
                    new RiderSupportFacts(true, RIDER_ID, "ACTIVE", NOW.minusSeconds(180), 17.402, 78.504, NOW.minusSeconds(10)),
                    new DispatchSupportFacts(1, 0, 1, 0, 0, "ACCEPTED", NOW.minusSeconds(210), NOW.minusSeconds(180), NOW.minusSeconds(200)),
                    new DelayClassification(DelayReason.NO_DELAY_DETECTED, List.of("On track."), 120L),
                    new EtaEstimate(true, 8),
                    NOW);

            String answer = client.answer("Where is my order?", tools);
            assertThat(answer).contains("8 minutes");
            assertThat(capturedRequests).hasSize(2);
            String systemText = capturedRequests.get(0).path("systemInstruction").path("parts").get(0).path("text").asText();
            assertThat(systemText)
                    .contains("etaMinutes")
                    .contains("straight-line")
                    .contains("Never calculate, adjust, or invent a different ETA");
            JsonNode resultNode = capturedRequests.get(1).path("contents").get(2).path("parts").get(0)
                    .path("functionResponse").path("response").path("result");
            assertThat(resultNode.path("etaAvailable").asBoolean()).isTrue();
            assertThat(resultNode.path("etaMinutes").asInt()).isEqualTo(8);
        } finally {
            server.stop(0);
        }
    }

    private void assertUnavailable(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(apiEx.getCode()).isEqualTo("SUPPORT_AI_UNAVAILABLE");
                    assertThat(apiEx.getMessage()).doesNotContain("secret").doesNotContain("stub-key-value");
                });
    }

    private RestClient buildRestClient(String baseUrl, int timeoutSeconds) {
        Duration timeout = Duration.ofSeconds(timeoutSeconds);
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(timeout);
        factory.setReadTimeout(timeout);
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    private void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
