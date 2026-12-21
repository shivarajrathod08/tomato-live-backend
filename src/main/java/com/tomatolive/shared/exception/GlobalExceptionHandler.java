package com.tomatolive.shared.exception;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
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

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> handleValidationException(
            MethodArgumentNotValidException exception, HttpServletRequest request) {
        List<String> details = exception.getBindingResult().getFieldErrors().stream()
                .sorted(Comparator.comparing(FieldError::getField)
                        .thenComparing(error -> Objects.requireNonNullElse(error.getDefaultMessage(), "")))
                .map(error -> error.getField() + ": " + Objects.requireNonNullElse(error.getDefaultMessage(), ""))
                .toList();
        ApiError body = new ApiError(
                Instant.now(clock),
                HttpStatus.BAD_REQUEST.value(),
                HttpStatus.BAD_REQUEST.name(),
                "Request validation failed.",
                request.getRequestURI(),
                "VALIDATION_ERROR",
                details);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }
}
