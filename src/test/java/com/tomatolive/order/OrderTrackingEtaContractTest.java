package com.tomatolive.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.order.dto.OrderTrackingEvent;
import com.tomatolive.support.dto.DelayReason;
import com.tomatolive.support.dto.SupportAskResponse;
import com.tomatolive.support.repository.SupportFacts.DispatchSupportFacts;
import com.tomatolive.support.repository.SupportFacts.OrderSupportFacts;
import com.tomatolive.support.repository.SupportFacts.RiderSupportFacts;
import com.tomatolive.support.service.DelayClassifier.DelayClassification;
import com.tomatolive.support.tools.OrderSupportTools;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class OrderTrackingEtaContractTest {

    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void trackingEventExposesEtaMinutesAndEtaAvailableFields() throws Exception {
        OrderTrackingEvent event = new OrderTrackingEvent(
                UUID.randomUUID(), "PICKED_UP", UUID.randomUUID(), 17.40, 78.50, NOW.minusSeconds(10));

        JsonNode json = objectMapper.readTree(objectMapper.writeValueAsString(event));
        assertThat(json.has("eta_available")).isTrue();
        assertThat(json.has("eta_minutes")).isTrue();
    }

    @Test
    void supportAskResponseExposesEtaMinutesFieldAlongsideEtaAvailable() throws Exception {
        SupportAskResponse response = new SupportAskResponse(
                UUID.randomUUID(),
                "Your order is on the way.",
                DelayReason.NO_DELAY_DETECTED,
                List.of("Rider location is fresh."),
                false);

        JsonNode json = objectMapper.readTree(objectMapper.writeValueAsString(response));
        assertThat(json.has("etaAvailable")).isTrue();
        assertThat(json.has("etaMinutes")).isTrue();
    }

    @Test
    void delayClassificationToolResultExposesEtaMinutesFieldAlongsideEtaAvailable() throws Exception {
        OrderSupportTools tools = new OrderSupportTools(
                new OrderSupportFacts(UUID.randomUUID(), UUID.randomUUID(), "PICKED_UP", "SUCCEEDED", NOW.minusSeconds(300), NOW.minusSeconds(120)),
                new RiderSupportFacts(true, UUID.randomUUID(), "ACTIVE", NOW.minusSeconds(180), 17.40, 78.50, NOW.minusSeconds(10)),
                new DispatchSupportFacts(1, 0, 1, 0, 0, "ACCEPTED", NOW.minusSeconds(200), NOW.minusSeconds(170), NOW.minusSeconds(180)),
                new DelayClassification(DelayReason.NO_DELAY_DETECTED, List.of("On track."), 120L),
                NOW);

        JsonNode json = objectMapper.readTree(objectMapper.writeValueAsString(tools.getDelayClassificationFacts()));
        assertThat(json.has("etaAvailable")).isTrue();
        assertThat(json.has("etaMinutes")).isTrue();
    }
}
