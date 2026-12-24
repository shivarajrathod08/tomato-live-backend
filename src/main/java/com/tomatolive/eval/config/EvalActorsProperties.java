package com.tomatolive.eval.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "tomato.eval")
public record EvalActorsProperties(boolean actorsEnabled) {
}
