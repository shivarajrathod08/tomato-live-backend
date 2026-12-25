package com.tomatolive.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.order.repository.OrderPaymentSnapshot;
import com.tomatolive.order.repository.OrderRepository;
import com.tomatolive.payment.dto.VerifiedPaymentEvent;
import com.tomatolive.payment.repository.PaymentRepository;
import com.tomatolive.payment.repository.PaymentWebhookEventRepository;
import com.tomatolive.payment.service.PaymentWebhookProcessingService;
import com.tomatolive.shared.exception.ApiException;
import com.tomatolive.shared.persistence.OutboxEventRepository;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class PaymentWebhookProcessingServiceTest {

    @Test
    void rejectsUnsupportedEventTypeBeforeAnyPersistenceInteraction() {
        OrderRepository orderRepository = mock(OrderRepository.class);
        PaymentRepository paymentRepository = mock(PaymentRepository.class);
        PaymentWebhookEventRepository webhookEventRepository = mock(PaymentWebhookEventRepository.class);
        OutboxEventRepository outboxEventRepository = mock(OutboxEventRepository.class);
        Clock clock = Clock.fixed(Instant.parse("2026-12-24T06:00:00Z"), ZoneOffset.UTC);

        PaymentWebhookProcessingService service = new PaymentWebhookProcessingService(
                orderRepository, paymentRepository, webhookEventRepository, outboxEventRepository, new ObjectMapper(), clock);

        VerifiedPaymentEvent unsupported = new VerifiedPaymentEvent(
                "evt_unsupported",
                "payment.refunded",
                UUID.randomUUID(),
                "pay_unsupported",
                new BigDecimal("100.00"),
                "INR");

        assertThatThrownBy(() -> service.process(unsupported, "{}".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ApiException.class)
                .satisfies(error -> {
                    ApiException apiException = (ApiException) error;
                    assertThat(apiException.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(apiException.getCode()).isEqualTo("INVALID_WEBHOOK_EVENT");
                    assertThat(apiException.getMessage()).isEqualTo("Invalid webhook event payload.");
                });

        verifyNoInteractions(webhookEventRepository, orderRepository, paymentRepository, outboxEventRepository);
    }

    @Test
    void rejectsSuccessfulPaymentForCancelledOrderWithoutCreatingPaymentOrOutbox() {
        UUID orderId = UUID.randomUUID();
        OrderRepository orderRepository = mock(OrderRepository.class);
        PaymentRepository paymentRepository = mock(PaymentRepository.class);
        PaymentWebhookEventRepository webhookEventRepository = mock(PaymentWebhookEventRepository.class);
        OutboxEventRepository outboxEventRepository = mock(OutboxEventRepository.class);
        Clock clock = Clock.fixed(Instant.parse("2026-12-24T06:00:00Z"), ZoneOffset.UTC);

        when(webhookEventRepository.insertReceivedIfAbsent(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(true);
        when(orderRepository.findForPaymentUpdate(orderId))
                .thenReturn(Optional.of(new OrderPaymentSnapshot(
                        orderId,
                        UUID.randomUUID(),
                        "CANCELLED",
                        new BigDecimal("100.00"),
                        "INR",
                        "PENDING")));

        PaymentWebhookProcessingService service = new PaymentWebhookProcessingService(
                orderRepository, paymentRepository, webhookEventRepository, outboxEventRepository, new ObjectMapper(), clock);

        VerifiedPaymentEvent succeeded = new VerifiedPaymentEvent(
                "evt_cancelled",
                "payment.succeeded",
                orderId,
                "pay_cancelled",
                new BigDecimal("100.00"),
                "INR");

        assertThatThrownBy(() -> service.process(succeeded, "{}".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ApiException.class)
                .satisfies(error -> {
                    ApiException apiException = (ApiException) error;
                    assertThat(apiException.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(apiException.getCode()).isEqualTo("ORDER_CANCELLED");
                });

        verifyNoInteractions(paymentRepository, outboxEventRepository);
    }
}
