package com.tomatolive.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.order.repository.OrderPaymentSnapshot;
import com.tomatolive.order.repository.OrderRepository;
import com.tomatolive.payment.dto.VerifiedPaymentEvent;
import com.tomatolive.payment.repository.PaymentRepository;
import com.tomatolive.payment.repository.PaymentWebhookEventRepository;
import com.tomatolive.payment.repository.WebhookEventRecord;
import com.tomatolive.shared.exception.ApiException;
import com.tomatolive.shared.persistence.OutboxEventRepository;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentWebhookProcessingService {

    public static final String PROVIDER_ID = "payment_webhook";
    private static final String EVENT_SUCCEEDED = "payment.succeeded";
    private static final String EVENT_FAILED = "payment.failed";
    private static final String STATUS_SUCCEEDED = "SUCCEEDED";
    private static final String STATUS_FAILED = "FAILED";
    private static final String STATUS_READY = "READY";
    private static final String STATUS_CANCELLED = "CANCELLED";
    private static final String OUTBOX_AGGREGATE_TYPE_ORDER = "ORDER";
    private static final String OUTBOX_EVENT_PAYMENT_SUCCEEDED = "ORDER_PAYMENT_SUCCEEDED";
    private static final String OUTBOX_EVENT_READY_FOR_DISPATCH = "ORDER_READY_FOR_DISPATCH";

    private final OrderRepository orderRepository;
    private final PaymentRepository paymentRepository;
    private final PaymentWebhookEventRepository webhookEventRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public PaymentWebhookProcessingService(
            OrderRepository orderRepository,
            PaymentRepository paymentRepository,
            PaymentWebhookEventRepository webhookEventRepository,
            OutboxEventRepository outboxEventRepository,
            ObjectMapper objectMapper,
            Clock clock) {
        this.orderRepository = orderRepository;
        this.paymentRepository = paymentRepository;
        this.webhookEventRepository = webhookEventRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public void process(VerifiedPaymentEvent event, byte[] rawBody) {
        String targetStatus = resolveTargetStatus(event.eventType());
        String payloadSha256 = sha256Hex(rawBody);
        OffsetDateTime now = OffsetDateTime.now(clock);
        UUID webhookEventId = UUID.randomUUID();

        boolean inserted = webhookEventRepository.insertReceivedIfAbsent(
                webhookEventId,
                PROVIDER_ID,
                event.eventId(),
                event.eventType(),
                event.amount(),
                payloadSha256,
                now);
        if (!inserted) {
            handleDuplicateEvent(event.eventId(), payloadSha256);
            return;
        }

        OrderPaymentSnapshot order = orderRepository.findForPaymentUpdate(event.orderId())
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        "ORDER_NOT_FOUND",
                        "Order not found."));

        validateOrderAcceptsPayment(event, order, targetStatus);

        UUID paymentId = UUID.randomUUID();
        boolean paymentInserted = paymentRepository.insertIfNoConflict(
                paymentId,
                order.id(),
                PROVIDER_ID,
                event.providerReference(),
                event.amount(),
                event.currency(),
                targetStatus,
                now);
        if (!paymentInserted) {
            throw conflict("PAYMENT_CONFLICT", "Payment could not be applied to the order.");
        }

        int updatedOrders = orderRepository.updatePaymentStatus(order.id(), targetStatus, now);
        if (updatedOrders != 1) {
            throw new IllegalStateException("Expected to update exactly one order payment status.");
        }

        if (STATUS_SUCCEEDED.equals(targetStatus)) {
            String outboxPayload = serializeOutboxPayload(new OrderPaymentSucceededPayload(
                    order.id(),
                    paymentId,
                    event.amount(),
                    event.currency(),
                    PROVIDER_ID,
                    event.providerReference()));
            boolean outboxInserted = outboxEventRepository.insertIfAbsent(
                    UUID.randomUUID(),
                    OUTBOX_AGGREGATE_TYPE_ORDER,
                    order.id(),
                    OUTBOX_EVENT_PAYMENT_SUCCEEDED,
                    outboxPayload,
                    now);
            if (!outboxInserted) {
                throw conflict("PAYMENT_CONFLICT", "Payment could not be applied to the order.");
            }
            if (STATUS_READY.equals(order.status())) {
                String dispatchPayload = serializeOutboxPayload(
                        new OrderReadyForDispatchPayload(order.id(), order.restaurantId()));
                outboxEventRepository.insertIfAbsent(
                        UUID.randomUUID(),
                        OUTBOX_AGGREGATE_TYPE_ORDER,
                        order.id(),
                        OUTBOX_EVENT_READY_FOR_DISPATCH,
                        dispatchPayload,
                        now);
            }
        }

        int updatedEvents = webhookEventRepository.markProcessed(webhookEventId, order.id(), now);
        if (updatedEvents != 1) {
            throw new IllegalStateException("Expected to mark exactly one webhook event processed.");
        }
    }

    private void handleDuplicateEvent(String eventId, String payloadSha256) {
        WebhookEventRecord existing = webhookEventRepository
                .findByProviderAndEventId(PROVIDER_ID, eventId)
                .orElseThrow(() -> new IllegalStateException("Concurrent webhook event record not found."));
        if (!existing.payloadSha256().equals(payloadSha256)) {
            throw conflict(
                    "WEBHOOK_EVENT_CONFLICT",
                    "Webhook event ID was already used with a different payload.");
        }
        if (!"PROCESSED".equals(existing.outcome())) {
            throw conflict(
                    "WEBHOOK_EVENT_CONFLICT",
                    "Webhook event was not processed consistently.");
        }
    }

    private String resolveTargetStatus(String eventType) {
        if (EVENT_SUCCEEDED.equals(eventType)) {
            return STATUS_SUCCEEDED;
        }
        if (EVENT_FAILED.equals(eventType)) {
            return STATUS_FAILED;
        }
        throw new ApiException(
                HttpStatus.BAD_REQUEST,
                "INVALID_WEBHOOK_EVENT",
                "Invalid webhook event payload.");
    }

    private void validateOrderAcceptsPayment(
            VerifiedPaymentEvent event,
            OrderPaymentSnapshot order,
            String targetStatus) {
        if (event.amount().compareTo(order.totalAmount()) != 0) {
            throw conflict("PAYMENT_AMOUNT_MISMATCH", "Payment amount does not match order total.");
        }
        if (!event.currency().equals(order.currency())) {
            throw conflict("PAYMENT_CURRENCY_MISMATCH", "Payment currency does not match order currency.");
        }
        if (STATUS_SUCCEEDED.equals(order.paymentStatus())) {
            throw conflict("PAYMENT_STATE_CONFLICT", "Order payment has already succeeded.");
        }
        if (STATUS_SUCCEEDED.equals(targetStatus) && STATUS_CANCELLED.equals(order.status())) {
            throw conflict("ORDER_CANCELLED", "Payment cannot succeed for a cancelled order.");
        }
    }

    private ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }

    private String serializeOutboxPayload(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize payment outbox event payload.");
        }
    }

    private String sha256Hex(byte[] rawBody) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(rawBody));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable.");
        }
    }

    private record OrderPaymentSucceededPayload(
            UUID orderId,
            UUID paymentId,
            BigDecimal amount,
            String currency,
            String provider,
            String providerReference) {
    }

    private record OrderReadyForDispatchPayload(UUID orderId, UUID restaurantId) {
    }
}
