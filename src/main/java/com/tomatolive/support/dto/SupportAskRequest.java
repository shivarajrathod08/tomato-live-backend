package com.tomatolive.support.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

@JsonIgnoreProperties(ignoreUnknown = true)
public record SupportAskRequest(
        @NotNull(message = "must not be null")
        UUID orderId,
        @NotBlank(message = "must not be blank")
        @Size(max = 500, message = "must not exceed 500 characters")
        String question) {
}
