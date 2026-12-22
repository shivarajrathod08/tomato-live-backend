package com.tomatolive.auth.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.shared.exception.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

@Component
public class JsonAccessDeniedHandler implements AccessDeniedHandler {

    private static final String FORBIDDEN_CODE = "FORBIDDEN";
    private static final String FORBIDDEN_MESSAGE = "Access denied.";

    private final ObjectMapper objectMapper;
    private final Clock clock;

    public JsonAccessDeniedHandler(ObjectMapper objectMapper, Clock clock) {
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Override
    public void handle(
            HttpServletRequest request,
            HttpServletResponse response,
            AccessDeniedException accessDeniedException) throws IOException {
        response.setStatus(HttpStatus.FORBIDDEN.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        ApiError error = new ApiError(
                Instant.now(clock),
                HttpStatus.FORBIDDEN.value(),
                HttpStatus.FORBIDDEN.name(),
                FORBIDDEN_MESSAGE,
                request.getRequestURI(),
                FORBIDDEN_CODE,
                List.of());
        objectMapper.writeValue(response.getOutputStream(), error);
    }
}
