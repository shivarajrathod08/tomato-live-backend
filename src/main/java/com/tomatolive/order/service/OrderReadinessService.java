package com.tomatolive.order.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.order.dto.OrderReadinessResponse;
import com.tomatolive.order.repository.OrderReadinessSnapshot;
import com.tomatolive.order.repository.OrderRepository;
import com.tomatolive.restaurant.repository.RestaurantRepository;
import com.tomatolive.shared.exception.ApiException;
import com.tomatolive.shared.persistence.OutboxEventRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderReadinessService {

    private static final String STATUS_READY = "READY";
    private static final String PAYMENT_SUCCEEDED = "SUCCEEDED";
    private static final Set<String> ALLOWED_SOURCE_STATUSES = Set.of("PLACED", "ACCEPTED");
    private static final String OUTBOX_AGGREGATE_TYPE_ORDER = "ORDER";
    private static final String OUTBOX_EVENT_READY_FOR_DISPATCH = "ORDER_READY_FOR_DISPATCH";

    private final RestaurantRepository restaurantRepository;
    private final OrderRepository orderRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final OrderTrackingBroadcaster orderTrackingBroadcaster;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public OrderReadinessService(
            RestaurantRepository restaurantRepository,
            OrderRepository orderRepository,
            OutboxEventRepository outboxEventRepository,
            OrderTrackingBroadcaster orderTrackingBroadcaster,
            ObjectMapper objectMapper,
            Clock clock) {
        this.restaurantRepository = restaurantRepository;
        this.orderRepository = orderRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.orderTrackingBroadcaster = orderTrackingBroadcaster;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public OrderReadinessResponse markReady(AuthenticatedPrincipal principal, UUID orderId) {
        UUID restaurantId = restaurantRepository.findIdByUserId(principal.userId())
                .orElseThrow(() -> new ApiException(
                        HttpStatus.FORBIDDEN,
                        "FORBIDDEN",
                        "Access denied."));

        OrderReadinessSnapshot order = orderRepository.findForReadinessUpdate(orderId)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        "ORDER_NOT_FOUND",
                        "Order not found."));

        if (!order.restaurantId().equals(restaurantId)) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "Access denied.");
        }

        if (STATUS_READY.equals(order.status())) {
            orderTrackingBroadcaster.publishAfterCommit(order.id());
        return new OrderReadinessResponse(order.id(), STATUS_READY, order.paymentStatus());
        }

        if (!ALLOWED_SOURCE_STATUSES.contains(order.status())) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "INVALID_ORDER_TRANSITION",
                    "Order cannot transition to READY.");
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        int updated = orderRepository.updateStatus(order.id(), STATUS_READY, now);
        if (updated != 1) {
            throw new IllegalStateException("Expected to update exactly one order status.");
        }

        orderRepository.insertStatusHistory(
                UUID.randomUUID(),
                order.id(),
                order.status(),
                STATUS_READY,
                principal.userId(),
                now);

        if (PAYMENT_SUCCEEDED.equals(order.paymentStatus())) {
            String payload = serializeDispatchPayload(new OrderReadyForDispatchPayload(order.id(), order.restaurantId()));
            outboxEventRepository.insertIfAbsent(
                    UUID.randomUUID(),
                    OUTBOX_AGGREGATE_TYPE_ORDER,
                    order.id(),
                    OUTBOX_EVENT_READY_FOR_DISPATCH,
                    payload,
                    now);
        }

        orderTrackingBroadcaster.publishAfterCommit(order.id());
        return new OrderReadinessResponse(order.id(), STATUS_READY, order.paymentStatus());
    }

    private String serializeDispatchPayload(OrderReadyForDispatchPayload payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize dispatch outbox event payload.");
        }
    }

    private record OrderReadyForDispatchPayload(UUID orderId, UUID restaurantId) {
    }
}
