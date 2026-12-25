package com.tomatolive.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.customer.repository.CustomerRepository;
import com.tomatolive.order.dto.OrderReadinessResponse;
import com.tomatolive.order.dto.UpdateOrderStatusRequest;
import com.tomatolive.order.repository.OrderReadinessSnapshot;
import com.tomatolive.order.repository.OrderRepository;
import com.tomatolive.order.repository.OrderRepository.ActiveAssignmentSnapshot;
import com.tomatolive.order.service.OrderStatusService;
import com.tomatolive.order.service.OrderTrackingBroadcaster;
import com.tomatolive.restaurant.repository.RestaurantRepository;
import com.tomatolive.rider.repository.RiderRepository;
import com.tomatolive.shared.exception.ApiException;
import com.tomatolive.shared.persistence.OutboxEventRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

class OrderStatusServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-25T10:00:00Z");

    private OrderRepository orderRepository;
    private RestaurantRepository restaurantRepository;
    private RiderRepository riderRepository;
    private OutboxEventRepository outboxEventRepository;
    private OrderTrackingBroadcaster broadcaster;
    private OrderStatusService service;

    private UUID restaurantUserId;
    private UUID restaurantId;
    private UUID riderUserId;
    private UUID riderId;
    private UUID orderId;

    @BeforeEach
    void setUp() {
        orderRepository = mock(OrderRepository.class);
        CustomerRepository customerRepository = mock(CustomerRepository.class);
        restaurantRepository = mock(RestaurantRepository.class);
        riderRepository = mock(RiderRepository.class);
        outboxEventRepository = mock(OutboxEventRepository.class);
        broadcaster = mock(OrderTrackingBroadcaster.class);
        service = new OrderStatusService(
                orderRepository,
                customerRepository,
                restaurantRepository,
                riderRepository,
                outboxEventRepository,
                broadcaster,
                new ObjectMapper(),
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC));

        restaurantUserId = UUID.randomUUID();
        restaurantId = UUID.randomUUID();
        riderUserId = UUID.randomUUID();
        riderId = UUID.randomUUID();
        orderId = UUID.randomUUID();

        when(restaurantRepository.findIdByUserId(restaurantUserId)).thenReturn(Optional.of(restaurantId));
        when(riderRepository.findIdByUserId(riderUserId)).thenReturn(Optional.of(riderId));
        when(orderRepository.updateStatus(eq(orderId), any(), any())).thenReturn(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "FAILED"})
    void rejectsAcceptedTransitionWhenPaymentHasNotSucceeded(String paymentStatus) {
        when(orderRepository.findForReadinessUpdate(orderId))
                .thenReturn(Optional.of(new OrderReadinessSnapshot(orderId, restaurantId, "PLACED", paymentStatus)));

        assertThatThrownBy(() -> service.updateStatus(
                restaurantPrincipal(), orderId, new UpdateOrderStatusRequest("ACCEPTED")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(apiEx.getCode()).isEqualTo("PAYMENT_REQUIRED");
                });

        verify(orderRepository, never()).updateStatus(any(), any(), any());
        verify(outboxEventRepository, never()).insertIfAbsent(any(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "FAILED"})
    void rejectsIdempotentAcceptedRequestWhenPaymentHasNotSucceeded(String paymentStatus) {
        when(orderRepository.findForReadinessUpdate(orderId))
                .thenReturn(Optional.of(new OrderReadinessSnapshot(orderId, restaurantId, "ACCEPTED", paymentStatus)));

        assertThatThrownBy(() -> service.updateStatus(
                restaurantPrincipal(), orderId, new UpdateOrderStatusRequest("ACCEPTED")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(apiEx.getCode()).isEqualTo("PAYMENT_REQUIRED");
                });

        verify(orderRepository, never()).updateStatus(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "FAILED", "SUCCEEDED"})
    void rejectsDirectPlacedToReadyTransition(String paymentStatus) {
        when(orderRepository.findForReadinessUpdate(orderId))
                .thenReturn(Optional.of(new OrderReadinessSnapshot(orderId, restaurantId, "PLACED", paymentStatus)));

        assertThatThrownBy(() -> service.updateStatus(
                restaurantPrincipal(), orderId, new UpdateOrderStatusRequest("READY")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(apiEx.getCode()).isEqualTo("INVALID_ORDER_TRANSITION");
                });

        verify(orderRepository, never()).updateStatus(any(), any(), any());
        verify(outboxEventRepository, never()).insertIfAbsent(any(), any(), any(), any(), any(), any());
    }

    @Test
    void allowsPlacedToAcceptedOnlyWhenPaymentSucceededAndDoesNotEmitDispatchEvent() {
        when(orderRepository.findForReadinessUpdate(orderId))
                .thenReturn(Optional.of(new OrderReadinessSnapshot(orderId, restaurantId, "PLACED", "SUCCEEDED")));

        OrderReadinessResponse response = service.updateStatus(
                restaurantPrincipal(), orderId, new UpdateOrderStatusRequest("ACCEPTED"));

        assertThat(response.status()).isEqualTo("ACCEPTED");
        assertThat(response.paymentStatus()).isEqualTo("SUCCEEDED");
        verify(orderRepository).updateStatus(eq(orderId), eq("ACCEPTED"), any());
        verify(outboxEventRepository, never()).insertIfAbsent(any(), any(), any(), any(), any(), any());
        verify(broadcaster).publishAfterCommit(orderId);
    }

    @Test
    void allowsAcceptedPaidOrderToReadyAndEmitsDispatchEvent() {
        when(orderRepository.findForReadinessUpdate(orderId))
                .thenReturn(Optional.of(new OrderReadinessSnapshot(orderId, restaurantId, "ACCEPTED", "SUCCEEDED")));

        OrderReadinessResponse response = service.updateStatus(
                restaurantPrincipal(), orderId, new UpdateOrderStatusRequest("READY"));

        assertThat(response.status()).isEqualTo("READY");
        verify(orderRepository).updateStatus(eq(orderId), eq("READY"), any());
        verify(outboxEventRepository).insertIfAbsent(
                any(), eq("ORDER"), eq(orderId), eq("ORDER_READY_FOR_DISPATCH"), any(), any());
    }

    @Test
    void allowsCancellationFromPlacedRegardlessOfPaymentAndFromAccepted() {
        when(orderRepository.findForReadinessUpdate(orderId))
                .thenReturn(Optional.of(new OrderReadinessSnapshot(orderId, restaurantId, "PLACED", "PENDING")));
        assertThat(service.updateStatus(
                restaurantPrincipal(), orderId, new UpdateOrderStatusRequest("CANCELLED")).status())
                .isEqualTo("CANCELLED");

        when(orderRepository.findForReadinessUpdate(orderId))
                .thenReturn(Optional.of(new OrderReadinessSnapshot(orderId, restaurantId, "ACCEPTED", "SUCCEEDED")));
        assertThat(service.updateStatus(
                restaurantPrincipal(), orderId, new UpdateOrderStatusRequest("CANCELLED")).status())
                .isEqualTo("CANCELLED");
    }

    @Test
    void allowsAssignedRiderToTransitionReadyToPickedUpAndPickedUpToDelivered() {
        UUID assignmentId = UUID.randomUUID();
        when(orderRepository.findActiveRiderAssignmentForUpdate(orderId))
                .thenReturn(Optional.of(new ActiveAssignmentSnapshot(assignmentId, riderId)));
        when(orderRepository.completeAssignment(eq(assignmentId), any())).thenReturn(1);
        when(orderRepository.decrementActiveAssignments(riderId)).thenReturn(1);

        when(orderRepository.findForReadinessUpdate(orderId))
                .thenReturn(Optional.of(new OrderReadinessSnapshot(orderId, restaurantId, "READY", "SUCCEEDED")));
        assertThat(service.updateStatus(
                riderPrincipal(), orderId, new UpdateOrderStatusRequest("PICKED_UP")).status())
                .isEqualTo("PICKED_UP");

        when(orderRepository.findForReadinessUpdate(orderId))
                .thenReturn(Optional.of(new OrderReadinessSnapshot(orderId, restaurantId, "PICKED_UP", "SUCCEEDED")));
        assertThat(service.updateStatus(
                riderPrincipal(), orderId, new UpdateOrderStatusRequest("DELIVERED")).status())
                .isEqualTo("DELIVERED");
        verify(orderRepository).completeAssignment(eq(assignmentId), any());
        verify(orderRepository).decrementActiveAssignments(riderId);
    }

    @Test
    void rejectsIdempotentDeliveredStatusFromRestaurantWithForbidden() {
        when(orderRepository.findForReadinessUpdate(orderId))
                .thenReturn(Optional.of(new OrderReadinessSnapshot(orderId, restaurantId, "DELIVERED", "SUCCEEDED")));

        assertThatThrownBy(() -> service.updateStatus(
                restaurantPrincipal(), orderId, new UpdateOrderStatusRequest("DELIVERED")))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    private AuthenticatedPrincipal restaurantPrincipal() {
        return new AuthenticatedPrincipal(restaurantUserId, "RESTAURANT");
    }

    private AuthenticatedPrincipal riderPrincipal() {
        return new AuthenticatedPrincipal(riderUserId, "RIDER");
    }
}
