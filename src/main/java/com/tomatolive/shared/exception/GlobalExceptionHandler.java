package com.tomatolive.shared.exception;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private final Clock clock;

    public GlobalExceptionHandler(Clock clock) {
        this.clock = clock;
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiError> handleApiException(
            ApiException exception, HttpServletRequest request) {
        ApiError body = new ApiError(
                Instant.now(clock),
                exception.getStatus().value(),
                exception.getStatus().name(),
                exception.getMessage(),
                request.getRequestURI(),
                exception.getCode(),
                List.of());
        return ResponseEntity.status(exception.getStatus()).body(body);
    }
}
