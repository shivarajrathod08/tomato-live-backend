package com.tomatolive.order.controller;

import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.order.dto.CreateOrderRequest;
import com.tomatolive.order.dto.OrderReadinessResponse;
import com.tomatolive.order.dto.OrderResponse;
import com.tomatolive.order.dto.UpdateOrderStatusRequest;
import com.tomatolive.order.service.OrderCreationService;
import com.tomatolive.order.service.OrderReadinessService;
import com.tomatolive.order.service.OrderStatusService;
import com.tomatolive.shared.config.OpenApiConfiguration;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
@SecurityRequirement(name = OpenApiConfiguration.BEARER_AUTH_SCHEME)
public class OrderController {

    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    private final OrderCreationService orderCreationService;
    private final OrderReadinessService orderReadinessService;
    private final OrderStatusService orderStatusService;

    public OrderController(
            OrderCreationService orderCreationService,
            OrderReadinessService orderReadinessService,
            OrderStatusService orderStatusService) {
        this.orderCreationService = orderCreationService;
        this.orderReadinessService = orderReadinessService;
        this.orderStatusService = orderStatusService;
    }

    @PostMapping
    @PreAuthorize("hasRole('CUSTOMER')")
    @ResponseStatus(HttpStatus.CREATED)
    public OrderResponse createOrder(
            @RequestHeader(value = IDEMPOTENCY_KEY_HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request,
            Authentication authentication) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        return orderCreationService.createOrder(principal, idempotencyKey, request);
    }

    @PostMapping("/{orderId}/ready")
    @PreAuthorize("hasRole('RESTAURANT')")
    public OrderReadinessResponse markReady(
            @PathVariable UUID orderId,
            Authentication authentication) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        return orderReadinessService.markReady(principal, orderId);
    }

    @PostMapping("/{id}/status")
    @PreAuthorize("hasAnyRole('RESTAURANT', 'RIDER')")
    public OrderReadinessResponse updateStatus(
            @PathVariable("id") UUID orderId,
            @Valid @RequestBody UpdateOrderStatusRequest request,
            Authentication authentication) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        return orderStatusService.updateStatus(principal, orderId, request);
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')")
    public OrderResponse getOrder(
            @PathVariable("id") UUID orderId,
            Authentication authentication) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        return orderStatusService.getOrder(principal, orderId);
    }
}
