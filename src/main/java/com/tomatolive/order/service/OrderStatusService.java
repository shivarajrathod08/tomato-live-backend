package com.tomatolive.order.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.customer.repository.CustomerRepository;
import com.tomatolive.order.dto.OrderItemResponse;
import com.tomatolive.order.dto.OrderReadinessResponse;
import com.tomatolive.order.dto.OrderResponse;
import com.tomatolive.order.dto.UpdateOrderStatusRequest;
import com.tomatolive.order.repository.OrderReadinessSnapshot;
import com.tomatolive.order.repository.OrderRepository;
import com.tomatolive.order.repository.OrderRepository.ActiveAssignmentSnapshot;
import com.tomatolive.order.repository.OrderRepository.OrderDetailSnapshot;
import com.tomatolive.restaurant.repository.RestaurantRepository;
import com.tomatolive.rider.repository.RiderRepository;
import com.tomatolive.shared.exception.ApiException;
import com.tomatolive.shared.persistence.OutboxEventRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderStatusService {

    private static final String ROLE_CUSTOMER = "CUSTOMER";
    private static final String ROLE_RESTAURANT = "RESTAURANT";
    private static final String ROLE_RIDER = "RIDER";
    private static final String ROLE_ADMIN = "ADMIN";
    private static final String STATUS_PLACED = "PLACED";
    private static final String STATUS_ACCEPTED = "ACCEPTED";
    private static final String STATUS_READY = "READY";
    private static final String STATUS_PICKED_UP = "PICKED_UP";
    private static final String STATUS_DELIVERED = "DELIVERED";
    private static final String STATUS_CANCELLED = "CANCELLED";
    private static final String PAYMENT_SUCCEEDED = "SUCCEEDED";
    private static final String OUTBOX_AGGREGATE_TYPE_ORDER = "ORDER";
    private static final String OUTBOX_EVENT_READY_FOR_DISPATCH = "ORDER_READY_FOR_DISPATCH";

    private static final Map<String, Set<String>> VALID_TRANSITIONS = Map.of(
            STATUS_PLACED, Set.of(STATUS_ACCEPTED, STATUS_CANCELLED),
            STATUS_ACCEPTED, Set.of(STATUS_READY, STATUS_CANCELLED),
            STATUS_READY, Set.of(STATUS_PICKED_UP),
            STATUS_PICKED_UP, Set.of(STATUS_DELIVERED),
            STATUS_DELIVERED, Set.of(),
            STATUS_CANCELLED, Set.of());

    private static final Set<String> RESTAURANT_TARGETS = Set.of(STATUS_ACCEPTED, STATUS_READY, STATUS_CANCELLED);
    private static final Set<String> RIDER_TARGETS = Set.of(STATUS_PICKED_UP, STATUS_DELIVERED);

    private final OrderRepository orderRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final OrderTrackingBroadcaster orderTrackingBroadcaster;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public OrderStatusService(
            OrderRepository orderRepository,
            CustomerRepository customerRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            OutboxEventRepository outboxEventRepository,
            OrderTrackingBroadcaster orderTrackingBroadcaster,
            ObjectMapper objectMapper,
            Clock clock) {
        this.orderRepository = orderRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.outboxEventRepository = outboxEventRepository;
        this.orderTrackingBroadcaster = orderTrackingBroadcaster;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public OrderReadinessResponse updateStatus(
            AuthenticatedPrincipal principal,
            UUID orderId,
            UpdateOrderStatusRequest request) {
        String role = principal.role();
        String targetStatus = request.status();

        UUID restaurantId = null;
        UUID riderId = null;
        if (ROLE_RESTAURANT.equals(role)) {
            restaurantId = restaurantRepository.findIdByUserId(principal.userId())
                    .orElseThrow(this::forbidden);
        } else if (ROLE_RIDER.equals(role)) {
            riderId = riderRepository.findIdByUserId(principal.userId())
                    .orElseThrow(this::forbidden);
        } else {
            throw forbidden();
        }

        OrderReadinessSnapshot order = orderRepository.findForReadinessUpdate(orderId)
                .orElseThrow(this::orderNotFound);

        ActiveAssignmentSnapshot activeAssignment = null;
        if (ROLE_RESTAURANT.equals(role)) {
            if (!order.restaurantId().equals(restaurantId)) {
                throw forbidden();
            }
        } else {
            activeAssignment = orderRepository.findActiveRiderAssignmentForUpdate(orderId)
                    .orElseThrow(this::forbidden);
            if (!activeAssignment.riderId().equals(riderId)) {
                throw forbidden();
            }
        }

        if (order.status().equals(targetStatus)) {
            requireRoleCanRequestStatus(role, targetStatus);
            requirePaymentSucceededForAccept(targetStatus, order.paymentStatus());
            return new OrderReadinessResponse(order.id(), order.status(), order.paymentStatus());
        }

        Set<String> allowedTargets = VALID_TRANSITIONS.getOrDefault(order.status(), Set.of());
        if (!allowedTargets.contains(targetStatus)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "INVALID_ORDER_TRANSITION",
                    "Order cannot transition to " + targetStatus + ".");
        }

        requireRoleCanRequestStatus(role, targetStatus);
        requirePaymentSucceededForAccept(targetStatus, order.paymentStatus());

        OffsetDateTime now = OffsetDateTime.now(clock);
        int updated = orderRepository.updateStatus(order.id(), targetStatus, now);
        if (updated != 1) {
            throw new IllegalStateException("Expected to update exactly one order status.");
        }

        orderRepository.insertStatusHistory(
                UUID.randomUUID(),
                order.id(),
                order.status(),
                targetStatus,
                principal.userId(),
                now);

        if (STATUS_READY.equals(targetStatus) && PAYMENT_SUCCEEDED.equals(order.paymentStatus())) {
            String payload = serializeDispatchPayload(
                    new OrderReadyForDispatchPayload(order.id(), order.restaurantId()));
            outboxEventRepository.insertIfAbsent(
                    UUID.randomUUID(),
                    OUTBOX_AGGREGATE_TYPE_ORDER,
                    order.id(),
                    OUTBOX_EVENT_READY_FOR_DISPATCH,
                    payload,
                    now);
        }

        if (STATUS_DELIVERED.equals(targetStatus)) {
            if (activeAssignment == null
                    || orderRepository.completeAssignment(activeAssignment.id(), now) != 1
                    || orderRepository.decrementActiveAssignments(activeAssignment.riderId()) != 1) {
                throw new IllegalStateException("Failed to complete rider assignment on delivery.");
            }
        }

        orderTrackingBroadcaster.publishAfterCommit(order.id());
        return new OrderReadinessResponse(order.id(), targetStatus, order.paymentStatus());
    }

    @Transactional(readOnly = true)
    public void authorizeOrderAccess(AuthenticatedPrincipal principal, UUID orderId) {
        OrderDetailSnapshot order = orderRepository.findById(orderId)
                .orElseThrow(this::orderNotFound);
        authorizeOrderRead(principal, order);
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(AuthenticatedPrincipal principal, UUID orderId) {
        OrderDetailSnapshot order = orderRepository.findById(orderId)
                .orElseThrow(this::orderNotFound);
        authorizeOrderRead(principal, order);
        List<OrderItemResponse> items = orderRepository.findItemsByOrderId(order.id());
        return new OrderResponse(
                order.id(),
                order.customerId(),
                order.restaurantId(),
                order.status(),
                order.paymentStatus(),
                order.totalAmount(),
                order.deliveryLatitude(),
                order.deliveryLongitude(),
                items,
                order.createdAt());
    }

    private void authorizeOrderRead(AuthenticatedPrincipal principal, OrderDetailSnapshot order) {
        String role = principal.role();
        if (ROLE_ADMIN.equals(role)) {
            return;
        }
        if (ROLE_CUSTOMER.equals(role)) {
            UUID customerId = customerRepository.findIdByUserId(principal.userId())
                    .orElseThrow(this::forbidden);
            if (!order.customerId().equals(customerId)) {
                throw forbidden();
            }
            return;
        }
        if (ROLE_RESTAURANT.equals(role)) {
            UUID restaurantId = restaurantRepository.findIdByUserId(principal.userId())
                    .orElseThrow(this::forbidden);
            if (!order.restaurantId().equals(restaurantId)) {
                throw forbidden();
            }
            return;
        }
        if (ROLE_RIDER.equals(role)) {
            UUID riderId = riderRepository.findIdByUserId(principal.userId())
                    .orElseThrow(this::forbidden);
            if (!orderRepository.hasRiderAssignmentForOrder(order.id(), riderId)) {
                throw forbidden();
            }
            return;
        }
        throw forbidden();
    }

    private String serializeDispatchPayload(OrderReadyForDispatchPayload payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize dispatch outbox event payload.");
        }
    }

    private void requireRoleCanRequestStatus(String role, String targetStatus) {
        if (ROLE_RESTAURANT.equals(role) && !RESTAURANT_TARGETS.contains(targetStatus)) {
            throw forbidden();
        }
        if (ROLE_RIDER.equals(role) && !RIDER_TARGETS.contains(targetStatus)) {
            throw forbidden();
        }
    }

    private void requirePaymentSucceededForAccept(String targetStatus, String paymentStatus) {
        if (STATUS_ACCEPTED.equals(targetStatus) && !PAYMENT_SUCCEEDED.equals(paymentStatus)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "PAYMENT_REQUIRED",
                    "Order cannot be accepted before payment succeeds.");
        }
    }

    private ApiException forbidden() {
        return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied.");
    }

    private ApiException orderNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found.");
    }

    private record OrderReadyForDispatchPayload(UUID orderId, UUID restaurantId) {
    }
}
