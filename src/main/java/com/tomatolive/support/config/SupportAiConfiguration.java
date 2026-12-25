package com.tomatolive.support.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.support.service.GeminiSupportClient;
import com.tomatolive.support.service.SupportAiClient;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
@EnableConfigurationProperties(SupportAiProperties.class)
public class SupportAiConfiguration {

    @Bean
    SupportAiClient supportAiClient(SupportAiProperties properties, ObjectMapper objectMapper) {
        if (!properties.isConfigured()) {
            return new GeminiSupportClient(null, properties, objectMapper);
        }
        Duration timeout = Duration.ofSeconds(properties.timeoutSeconds());
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(timeout);
        requestFactory.setReadTimeout(timeout);

        RestClient restClient = RestClient.builder()
                .baseUrl(properties.baseUrl())
                .requestFactory(requestFactory)
                .build();
        return new GeminiSupportClient(restClient, properties, objectMapper);
    }
}
