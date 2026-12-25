package com.tomatolive.eval.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.UUID;

public record EvalActorsResponse(
        List<EvalRiderActor> riders,
        List<EvalActor> restaurants,
        List<EvalActor> customers) {

    public record EvalRiderActor(
            UUID id,
            @JsonProperty("user_id") UUID userId,
            String token,
            int capacity) {
    }

    public record EvalActor(
            UUID id,
            @JsonProperty("user_id") UUID userId,
            String token) {
    }
}
