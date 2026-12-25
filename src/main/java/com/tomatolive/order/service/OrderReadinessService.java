package com.tomatolive.order.service;

import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.order.dto.OrderReadinessResponse;
import com.tomatolive.order.dto.UpdateOrderStatusRequest;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class OrderReadinessService {

    private static final UpdateOrderStatusRequest READY_REQUEST = new UpdateOrderStatusRequest("READY");

    private final OrderStatusService orderStatusService;

    public OrderReadinessService(OrderStatusService orderStatusService) {
        this.orderStatusService = orderStatusService;
    }

    public OrderReadinessResponse markReady(AuthenticatedPrincipal principal, UUID orderId) {
        return orderStatusService.updateStatus(principal, orderId, READY_REQUEST);
    }
}
