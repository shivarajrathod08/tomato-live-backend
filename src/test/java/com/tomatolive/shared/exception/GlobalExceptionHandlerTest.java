package com.tomatolive.shared.exception;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.resource.NoResourceFoundException;

class GlobalExceptionHandlerTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-12-21T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void returnsStandardizedJsonErrorForApiException() throws Exception {
        MockMvc mockMvc = buildMockMvc();

        mockMvc.perform(get("/api/test/conflict"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.timestamp").value("2026-12-21T10:00:00Z"))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("This offer has expired."))
                .andExpect(jsonPath("$.path").value("/api/test/conflict"))
                .andExpect(jsonPath("$.code").value("OFFER_EXPIRED"))
                .andExpect(jsonPath("$.details").isArray())
                .andExpect(jsonPath("$.details").isEmpty());
    }

    @Test
    void returnsStandardizedValidationErrorWithSortedFieldDetails() throws Exception {
        MockMvc mockMvc = buildMockMvc();

        mockMvc.perform(post("/api/test/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quantity\":0,\"name\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.timestamp").value("2026-12-21T10:00:00Z"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Request validation failed."))
                .andExpect(jsonPath("$.path").value("/api/test/validate"))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", contains(
                        "name: must not be blank",
                        "quantity: must be at least 1")));
    }

    @Test
    void includesOnlyInvalidFieldsInValidationErrorDetails() throws Exception {
        MockMvc mockMvc = buildMockMvc();

        mockMvc.perform(post("/api/test/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Margherita\",\"quantity\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details", contains("quantity: must be at least 1")));
    }

    @Test
    void returnsSafeStandardizedErrorForUnexpectedException() throws Exception {
        MockMvc mockMvc = buildMockMvc();

        mockMvc.perform(get("/api/test/unexpected"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.timestamp").value("2026-12-21T10:00:00Z"))
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.error").value("INTERNAL_SERVER_ERROR"))
                .andExpect(jsonPath("$.message").value("An unexpected error occurred."))
                .andExpect(jsonPath("$.path").value("/api/test/unexpected"))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.details").isArray())
                .andExpect(jsonPath("$.details").isEmpty())
                .andExpect(content().string(not(containsString("SELECT"))))
                .andExpect(content().string(not(containsString("whsec_internal"))))
                .andExpect(content().string(not(containsString("IllegalStateException"))));
    }

    @Test
    void returnsStandardizedBadRequestForInvalidUuidPathParameter() throws Exception {
        MockMvc mockMvc = buildMockMvc();

        mockMvc.perform(get("/api/test/orders/not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.timestamp").value("2026-12-21T10:00:00Z"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Request validation failed."))
                .andExpect(jsonPath("$.path").value("/api/test/orders/not-a-uuid"))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details").isArray());
    }

    @Test
    void returnsStandardizedNotFoundForMissingResource() throws Exception {
        MockMvc mockMvc = buildMockMvc();

        mockMvc.perform(get("/api/test/missing-resource"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.timestamp").value("2026-12-21T10:00:00Z"))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Resource not found."))
                .andExpect(jsonPath("$.path").value("/api/test/missing-resource"))
                .andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.details").isArray())
                .andExpect(jsonPath("$.details").isEmpty());
    }

    @Test
    void returnsStandardizedMethodNotAllowedForUnsupportedHttpMethod() throws Exception {
        MockMvc mockMvc = buildMockMvc();

        mockMvc.perform(get("/api/test/validate"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.timestamp").value("2026-12-21T10:00:00Z"))
                .andExpect(jsonPath("$.status").value(405))
                .andExpect(jsonPath("$.error").value("METHOD_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value("HTTP method not allowed."))
                .andExpect(jsonPath("$.path").value("/api/test/validate"))
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"))
                .andExpect(jsonPath("$.details").isArray())
                .andExpect(jsonPath("$.details").isEmpty());
    }

    @Test
    void returnsStandardizedUnsupportedMediaTypeForWrongContentType() throws Exception {
        MockMvc mockMvc = buildMockMvc();

        mockMvc.perform(post("/api/test/validate")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain text"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.timestamp").value("2026-12-21T10:00:00Z"))
                .andExpect(jsonPath("$.status").value(415))
                .andExpect(jsonPath("$.error").value("UNSUPPORTED_MEDIA_TYPE"))
                .andExpect(jsonPath("$.message").value("Unsupported media type."))
                .andExpect(jsonPath("$.path").value("/api/test/validate"))
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"))
                .andExpect(jsonPath("$.details").isArray())
                .andExpect(jsonPath("$.details").isEmpty());
    }

    @Test
    void returnsStandardizedBadRequestForMissingRequiredParameterOrHeader() throws Exception {
        MockMvc mockMvc = buildMockMvc();

        mockMvc.perform(get("/api/test/required-param"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.timestamp").value("2026-12-21T10:00:00Z"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Request validation failed."))
                .andExpect(jsonPath("$.path").value("/api/test/required-param"))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details").isArray());

        mockMvc.perform(get("/api/test/required-header"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.timestamp").value("2026-12-21T10:00:00Z"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Request validation failed."))
                .andExpect(jsonPath("$.path").value("/api/test/required-header"))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.details").isArray());
    }

    private MockMvc buildMockMvc() {
        return MockMvcBuilders.standaloneSetup(new FailingController())
                .setControllerAdvice(new GlobalExceptionHandler(FIXED_CLOCK))
                .build();
    }

    record SampleRequest(
            @NotBlank(message = "must not be blank")
            String name,
            @Min(value = 1, message = "must be at least 1")
            int quantity) {
    }

    @RestController
    static class FailingController {

        @GetMapping("/api/test/conflict")
        String throwConflict() {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "This offer has expired.");
        }

        @PostMapping("/api/test/validate")
        String validate(@Valid @RequestBody SampleRequest request) {
            return request.name();
        }

        @GetMapping("/api/test/unexpected")
        String throwUnexpected() {
            throw new IllegalStateException("SELECT * FROM users WHERE secret='whsec_internal'");
        }

        @GetMapping("/api/test/orders/{id}")
        String getById(@PathVariable UUID id) {
            return id.toString();
        }

        @GetMapping("/api/test/missing-resource")
        String throwMissingResource() throws NoResourceFoundException {
            throw new NoResourceFoundException(HttpMethod.GET, "/api/test/missing-resource");
        }

        @GetMapping("/api/test/required-param")
        String requireParam(@RequestParam String filter) {
            return filter;
        }

        @GetMapping("/api/test/required-header")
        String requireHeader(@RequestHeader("X-Required-Header") String value) {
            return value;
        }
    }
}
