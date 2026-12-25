package com.tomatolive.order.controller;

import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.order.dto.OrderTrackingEvent;
import com.tomatolive.order.service.OrderStatusService;
import com.tomatolive.order.service.OrderTrackingBroadcaster;
import com.tomatolive.shared.config.OpenApiConfiguration;
import com.tomatolive.shared.exception.ApiError;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/orders")
@SecurityRequirement(name = OpenApiConfiguration.BEARER_AUTH_SCHEME)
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
    @Operation(
            summary = "Stream live order tracking updates via Server-Sent Events",
            description = "Emits order-tracking events derived from committed order and assigned rider state.",
            responses = {
                    @ApiResponse(
                            responseCode = "200",
                            description = "SSE stream emitting order-tracking events",
                            content = @Content(
                                    mediaType = MediaType.TEXT_EVENT_STREAM_VALUE,
                                    schema = @Schema(implementation = OrderTrackingEvent.class))),
                    @ApiResponse(
                            responseCode = "401",
                            description = "Unauthorized",
                            content = @Content(
                                    mediaType = MediaType.APPLICATION_JSON_VALUE,
                                    schema = @Schema(implementation = ApiError.class))),
                    @ApiResponse(
                            responseCode = "403",
                            description = "Forbidden",
                            content = @Content(
                                    mediaType = MediaType.APPLICATION_JSON_VALUE,
                                    schema = @Schema(implementation = ApiError.class))),
                    @ApiResponse(
                            responseCode = "404",
                            description = "Order not found",
                            content = @Content(
                                    mediaType = MediaType.APPLICATION_JSON_VALUE,
                                    schema = @Schema(implementation = ApiError.class)))
            })
    public SseEmitter trackOrder(
            @PathVariable("id") UUID orderId,
            Authentication authentication,
            HttpServletResponse response) {
        AuthenticatedPrincipal principal = (AuthenticatedPrincipal) authentication.getPrincipal();
        orderStatusService.authorizeOrderAccess(principal, orderId);
        SseEmitter emitter = orderTrackingBroadcaster.subscribe(orderId);
        response.setHeader("X-Accel-Buffering", "no");
        return emitter;
    }
}
