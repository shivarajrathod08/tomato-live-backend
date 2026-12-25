package com.tomatolive.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.order.service.EtaCalculator.EtaEstimate;
import com.tomatolive.shared.exception.ApiException;
import com.tomatolive.support.config.SupportAiConfiguration;
import com.tomatolive.support.config.SupportAiProperties;
import com.tomatolive.support.dto.DelayReason;
import com.tomatolive.support.repository.SupportFacts.DispatchSupportFacts;
import com.tomatolive.support.repository.SupportFacts.OrderSupportFacts;
import com.tomatolive.support.repository.SupportFacts.RiderSupportFacts;
import com.tomatolive.support.service.DelayClassifier.DelayClassification;
import com.tomatolive.support.service.SupportAiClient;
import com.tomatolive.support.tools.OrderSupportTools;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.annotation.UserConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;

class SupportAiConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withInitializer(context -> {
                try {
                    List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                            .load("application", new ClassPathResource("application.yml"));
                    for (PropertySource<?> source : sources) {
                        context.getEnvironment().getPropertySources().addLast(source);
                    }
                } catch (Exception exception) {
                    throw new IllegalStateException("Failed to load application.yml", exception);
                }
            })
            .withBean(ObjectMapper.class, () -> new ObjectMapper().findAndRegisterModules())
            .withConfiguration(UserConfigurations.of(SupportAiConfiguration.class));

    @Test
    void bindsDefaultModelToGemini35FlashLiteAndFailsClosedWhenKeyIsBlank() {
        contextRunner
                .withPropertyValues("GEMINI_API_KEY=")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    SupportAiProperties props = context.getBean(SupportAiProperties.class);
                    assertThat(props.model()).isEqualTo("gemini-3.5-flash-lite");
                    assertThat(props.baseUrl()).isEqualTo("https://generativelanguage.googleapis.com");
                    assertThat(props.timeoutSeconds()).isEqualTo(15);
                    assertThat(props.apiKey()).isBlank();
                    assertThat(props.isConfigured()).isFalse();
                    assertThat(props.toString()).contains("apiKey=[REDACTED]");

                    SupportAiClient client = context.getBean(SupportAiClient.class);
                    Instant now = Instant.parse("2026-12-25T12:00:00Z");
                    OrderSupportTools tools = new OrderSupportTools(
                            new OrderSupportFacts(UUID.randomUUID(), UUID.randomUUID(), "PLACED", "PENDING", now, now, 17.40, 78.50, 17.42, 78.52),
                            RiderSupportFacts.unassigned(),
                            new DispatchSupportFacts(0, 0, 0, 0, 0, null, null, null, null),
                            new DelayClassification(DelayReason.PAYMENT_PENDING, List.of("Payment pending."), 0L),
                            EtaEstimate.unavailable(),
                            now);
                    assertThatThrownBy(() -> client.answer("Where is my order?", tools))
                            .isInstanceOf(ApiException.class)
                            .satisfies(ex -> {
                                ApiException apiEx = (ApiException) ex;
                                assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                                assertThat(apiEx.getCode()).isEqualTo("SUPPORT_AI_UNAVAILABLE");
                            });
                });
    }

    @Test
    void allowsExplicitEnvironmentOverrideForModelAndPreservesFourToolDeclarations() {
        contextRunner
                .withPropertyValues("SUPPORT_AI_MODEL=gemini-custom-override")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    SupportAiProperties props = context.getBean(SupportAiProperties.class);
                    assertThat(props.model()).isEqualTo("gemini-custom-override");
                    assertThat(props.baseUrl()).isEqualTo("https://generativelanguage.googleapis.com");
                });

        List<String> toolNames = OrderSupportTools.functionDeclarations().stream()
                .map(entry -> (String) entry.get("name"))
                .toList();
        assertThat(toolNames).containsExactly(
                "getOrderInformation",
                "getRiderAssignmentAndLocation",
                "getDispatchInformation",
                "getDelayClassificationFacts");
    }
}
