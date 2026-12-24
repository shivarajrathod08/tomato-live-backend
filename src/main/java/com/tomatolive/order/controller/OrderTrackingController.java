package com.tomatolive.order.controller;

import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.order.service.OrderStatusService;
import com.tomatolive.order.service.OrderTrackingBroadcaster;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/orders")
public class OrderTrackingController {

    private final OrderStatusService orderStatusService;
    private final OrderTrackingBroadcaster orderTrackingBroadcaster;

    public OrderTrackingController(
            OrderStatusService orderStatusService,
            OrderTrackingBroadcaster orderTrackingBroadcaster) {
        this.orderStatusService = orderStatusService;
        this.orderTrackingBroadcaster = orderTrackingBroadcaster;
    }

    @GetMapping("/{id}/track")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')")
    public SseEmitter trackOrder(
            @PathVariable("id") UUID orderId,
            Authentication authentication) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        orderStatusService.authorizeOrderAccess(principal, orderId);
        return orderTrackingBroadcaster.subscribe(orderId);
    }
}
