package com.tomatolive.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.customer.repository.CustomerRepository;
import com.tomatolive.order.service.EtaCalculator;
import com.tomatolive.shared.exception.ApiException;
import com.tomatolive.support.dto.DelayReason;
import com.tomatolive.support.dto.SupportAskRequest;
import com.tomatolive.support.dto.SupportAskResponse;
import com.tomatolive.support.repository.SupportFacts.DispatchSupportFacts;
import com.tomatolive.support.repository.SupportFacts.OrderSupportFacts;
import com.tomatolive.support.repository.SupportFacts.RiderSupportFacts;
import com.tomatolive.support.repository.SupportQueryRepository;
import com.tomatolive.support.service.DelayClassifier;
import com.tomatolive.support.service.SupportAiClient;
import com.tomatolive.support.service.SupportService;
import com.tomatolive.support.tools.OrderSupportTools;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

class SupportServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");

    private CustomerRepository customerRepository;
    private SupportQueryRepository supportQueryRepository;
    private SupportAiClient supportAiClient;
    private SupportService service;

    private UUID customerUserId;
    private UUID customerId;
    private UUID otherCustomerId;
    private UUID orderId;

    @BeforeEach
    void setUp() {
        customerRepository = mock(CustomerRepository.class);
        supportQueryRepository = mock(SupportQueryRepository.class);
        supportAiClient = mock(SupportAiClient.class);
        service = new SupportService(
                customerRepository,
                supportQueryRepository,
                new DelayClassifier(),
                new EtaCalculator(),
                supportAiClient,
                Clock.fixed(NOW, ZoneOffset.UTC));

        customerUserId = UUID.randomUUID();
        customerId = UUID.randomUUID();
        otherCustomerId = UUID.randomUUID();
        orderId = UUID.randomUUID();
        when(customerRepository.findIdByUserId(customerUserId)).thenReturn(Optional.of(customerId));
    }

    @Test
    void rejectsCrossCustomerOrderWithoutCallingAiClient() {
        when(supportQueryRepository.findOrderSupportFacts(orderId))
                .thenReturn(Optional.of(new OrderSupportFacts(
                        orderId, otherCustomerId, "READY", "SUCCEEDED", NOW.minusSeconds(300), NOW.minusSeconds(200),
                        17.40, 78.50, 17.42, 78.52)));

        assertThatThrownBy(() -> service.ask(
                new AuthenticatedPrincipal(customerUserId, "CUSTOMER"),
                new SupportAskRequest(orderId, "Where is my order?")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));

        verifyNoInteractions(supportAiClient);
    }

    @Test
    void returnsNotFoundForMissingOrderWithoutCallingAiClient() {
        when(supportQueryRepository.findOrderSupportFacts(orderId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.ask(
                new AuthenticatedPrincipal(customerUserId, "CUSTOMER"),
                new SupportAskRequest(orderId, "Where is my order?")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(apiEx.getCode()).isEqualTo("ORDER_NOT_FOUND");
                });

        verifyNoInteractions(supportAiClient);
    }

    @Test
    void passesScopedToolsAndPreservesDeterministicDelayClassification() {
        when(supportQueryRepository.findOrderSupportFacts(orderId))
                .thenReturn(Optional.of(new OrderSupportFacts(
                        orderId, customerId, "READY", "SUCCEEDED", NOW.minusSeconds(400), NOW.minusSeconds(300),
                        17.40, 78.50, 17.42, 78.52)));
        when(supportQueryRepository.findRiderSupportFacts(orderId)).thenReturn(RiderSupportFacts.unassigned());
        when(supportQueryRepository.findDispatchSupportFacts(orderId)).thenReturn(new DispatchSupportFacts(
                2, 0, 0, 1, 1, "EXPIRED", NOW.minusSeconds(120), NOW.minusSeconds(90), NOW.minusSeconds(90)));
        when(supportAiClient.answer(eq("Why is it late?"), any(OrderSupportTools.class)))
                .thenReturn("Dispatch has retried twice. ETA is unavailable.");

        SupportAskResponse response = service.ask(
                new AuthenticatedPrincipal(customerUserId, "CUSTOMER"),
                new SupportAskRequest(orderId, "  Why is it late?  "));

        assertThat(response.orderId()).isEqualTo(orderId);
        assertThat(response.delayReason()).isEqualTo(DelayReason.DISPATCH_RETRIES);
        assertThat(response.etaAvailable()).isFalse();
        assertThat(response.etaMinutes()).isNull();
        assertThat(response.evidence()).anyMatch(line -> line.contains("2 offer(s)"));
        assertThat(response.answer()).contains("ETA is unavailable");

        ArgumentCaptor<OrderSupportTools> captor = ArgumentCaptor.forClass(OrderSupportTools.class);
        verify(supportAiClient).answer(eq("Why is it late?"), captor.capture());
        assertThat(captor.getValue().getOrderInformation().orderId()).isEqualTo(orderId);
        assertThat(captor.getValue().getRiderAssignmentAndLocation().riderAssigned()).isFalse();
        assertThat(captor.getValue().getDelayClassificationFacts().etaAvailable()).isFalse();
        assertThat(captor.getValue().getDelayClassificationFacts().etaMinutes()).isNull();
    }

    @Test
    void returnsDeterministicEtaMatchingSharedEtaCalculatorForFreshAssignedRider() {
        UUID riderId = UUID.randomUUID();
        when(supportQueryRepository.findOrderSupportFacts(orderId))
                .thenReturn(Optional.of(new OrderSupportFacts(
                        orderId, customerId, "PICKED_UP", "SUCCEEDED", NOW.minusSeconds(400), NOW.minusSeconds(120),
                        17.40, 78.50, 17.42, 78.52)));
        when(supportQueryRepository.findRiderSupportFacts(orderId)).thenReturn(new RiderSupportFacts(
                true, riderId, "ACTIVE", NOW.minusSeconds(150), 17.402, 78.504, NOW.minusSeconds(10)));
        when(supportQueryRepository.findDispatchSupportFacts(orderId)).thenReturn(new DispatchSupportFacts(
                1, 0, 1, 0, 0, "ACCEPTED", NOW.minusSeconds(180), NOW.minusSeconds(150), NOW.minusSeconds(150)));
        when(supportAiClient.answer(eq("Where is my order?"), any(OrderSupportTools.class)))
                .thenReturn("Your rider is on the way.");

        int expectedMinutes = new EtaCalculator()
                .calculate("PICKED_UP", riderId, 17.402, 78.504, NOW.minusSeconds(10),
                        17.40, 78.50, 17.42, 78.52, NOW)
                .etaMinutes();

        SupportAskResponse response = service.ask(
                new AuthenticatedPrincipal(customerUserId, "CUSTOMER"),
                new SupportAskRequest(orderId, "Where is my order?"));

        assertThat(response.etaAvailable()).isTrue();
        assertThat(response.etaMinutes()).isEqualTo(expectedMinutes).isPositive();

        ArgumentCaptor<OrderSupportTools> captor = ArgumentCaptor.forClass(OrderSupportTools.class);
        verify(supportAiClient).answer(eq("Where is my order?"), captor.capture());
        assertThat(captor.getValue().getDelayClassificationFacts().etaAvailable()).isTrue();
        assertThat(captor.getValue().getDelayClassificationFacts().etaMinutes()).isEqualTo(expectedMinutes);
    }
}
