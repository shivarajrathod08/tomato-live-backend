package com.tomatolive.support.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.shared.exception.ApiException;
import com.tomatolive.support.config.SupportAiProperties;
import com.tomatolive.support.tools.OrderSupportTools;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

public class GeminiSupportClient implements SupportAiClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(GeminiSupportClient.class);
    private static final int MAX_TOOL_ROUNDS = 4;

    static final String SYSTEM_PROMPT = """
            You are Tomato Live customer support. Answer only questions about the customer's order using the provided tools.
            Call the relevant tools before answering.
            Never invent order status, payment status, rider assignment, rider location, offer acceptance, delay reasons, or ETA.
            Never report a stale or missing rider location as current.
            Never override the backend delay classification returned by getDelayClassificationFacts.
            When getDelayClassificationFacts reports etaAvailable=true, report the exact etaMinutes returned by the backend and note that it is a straight-line distance estimate assuming average speed without traffic, road routing, or restaurant preparation time.
            Never calculate, adjust, or invent a different ETA.
            When etaAvailable=false, state clearly that ETA is currently unavailable.
            If data is missing or unavailable, state that explicitly instead of guessing.
            Keep the answer concise and factual.
            """;

    private final RestClient restClient;
    private final SupportAiProperties properties;
    private final ObjectMapper objectMapper;

    public GeminiSupportClient(
            RestClient restClient,
            SupportAiProperties properties,
            ObjectMapper objectMapper) {
        this.restClient = restClient;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    public String answer(String question, OrderSupportTools tools) {
        if (restClient == null || !properties.isConfigured()) {
            throw unavailable();
        }
        try {
            List<Map<String, Object>> contents = new ArrayList<>();
            contents.add(Map.of(
                    "role", "user",
                    "parts", List.of(Map.of("text", question))));

            for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
                Map<String, Object> requestBody = new LinkedHashMap<>();
                requestBody.put("systemInstruction", Map.of(
                        "parts", List.of(Map.of("text", SYSTEM_PROMPT))));
                requestBody.put("contents", contents);
                requestBody.put("tools", List.of(Map.of(
                        "functionDeclarations", OrderSupportTools.functionDeclarations())));
                requestBody.put("generationConfig", Map.of("temperature", 0.0));

                String rawResponse = restClient.post()
                        .uri("/v1beta/models/{model}:generateContent", properties.model())
                        .header("x-goog-api-key", properties.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(requestBody)
                        .retrieve()
                        .body(String.class);

                if (rawResponse == null || rawResponse.isBlank()) {
                    throw unavailable();
                }

                JsonNode root = objectMapper.readTree(rawResponse);
                JsonNode candidates = root.path("candidates");
                if (!candidates.isArray() || candidates.isEmpty()) {
                    throw unavailable();
                }
                JsonNode modelContent = candidates.get(0).path("content");
                JsonNode parts = modelContent.path("parts");
                if (!parts.isArray() || parts.isEmpty()) {
                    throw unavailable();
                }

                List<JsonNode> functionCalls = new ArrayList<>();
                StringBuilder textBuilder = new StringBuilder();
                for (JsonNode part : parts) {
                    if (part.has("functionCall")) {
                        functionCalls.add(part.get("functionCall"));
                    } else if (part.has("text") && part.get("text").isTextual()) {
                        if (!textBuilder.isEmpty()) {
                            textBuilder.append('\n');
                        }
                        textBuilder.append(part.get("text").asText());
                    }
                }

                if (functionCalls.isEmpty()) {
                    String finalAnswer = textBuilder.toString().trim();
                    if (finalAnswer.isEmpty()) {
                        throw unavailable();
                    }
                    return finalAnswer;
                }

                List<Map<String, Object>> modelParts = new ArrayList<>();
                for (JsonNode part : parts) {
                    modelParts.add(objectMapper.convertValue(part, new TypeReference<Map<String, Object>>() {
                    }));
                }
                contents.add(Map.of("role", "model", "parts", modelParts));

                List<Map<String, Object>> responseParts = new ArrayList<>();
                for (JsonNode call : functionCalls) {
                    String toolName = call.path("name").asText("");
                    if (toolName.isBlank()) {
                        throw unavailable();
                    }
                    Object toolResult = tools.invoke(toolName);
                    responseParts.add(Map.of(
                            "functionResponse", Map.of(
                                    "name", toolName,
                                    "response", Map.of("result", toolResult))));
                }
                contents.add(Map.of("role", "user", "parts", responseParts));
            }
            throw unavailable();
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            LOGGER.warn("Support AI provider call failed with {}", exception.getClass().getSimpleName());
            throw unavailable();
        }
    }

    private static ApiException unavailable() {
        return new ApiException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "SUPPORT_AI_UNAVAILABLE",
                "AI support service is currently unavailable.");
    }
}
