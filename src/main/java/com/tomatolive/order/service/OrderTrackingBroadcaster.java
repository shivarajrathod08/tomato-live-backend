package com.tomatolive.order.service;

import com.tomatolive.order.dto.OrderTrackingEvent;
import com.tomatolive.order.repository.OrderRepository;
import com.tomatolive.shared.exception.ApiException;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class OrderTrackingBroadcaster {

    private static final String EVENT_NAME = "order-tracking";
    private static final long SSE_TIMEOUT_MILLIS = 300_000L;
    private static final int MAX_SUBSCRIBERS_PER_ORDER = 50;

    private final OrderRepository orderRepository;
    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> subscribers = new ConcurrentHashMap<>();

    public OrderTrackingBroadcaster(OrderRepository orderRepository) {
        this.orderRepository = orderRepository;
    }

    public SseEmitter subscribe(UUID orderId) {
        OrderTrackingEvent initialSnapshot = orderRepository.findTrackingSnapshot(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found."));

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MILLIS);
        CopyOnWriteArrayList<SseEmitter> list = subscribers.compute(orderId, (key, existing) -> {
            CopyOnWriteArrayList<SseEmitter> target = existing == null ? new CopyOnWriteArrayList<>() : existing;
            if (target.size() >= MAX_SUBSCRIBERS_PER_ORDER) {
                throw new ApiException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "TOO_MANY_SUBSCRIBERS",
                        "Maximum tracking subscribers reached for this order.");
            }
            target.add(emitter);
            return target;
        });

        Runnable cleanup = () -> removeSubscriber(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(error -> cleanup.run());

        if (!sendEvent(emitter, initialSnapshot)) {
            list.remove(emitter);
            removeIfEmpty(orderId, list);
            emitter.complete();
        }
        return emitter;
    }

    public void publishAfterCommit(UUID orderId) {
        if (!hasSubscribers(orderId)) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publishLatest(orderId);
                }
            });
        } else {
            publishLatest(orderId);
        }
    }

    public void publishRiderLocationAfterCommit(UUID riderId) {
        if (subscribers.isEmpty()) {
            return;
        }
        List<UUID> orderIds = orderRepository.findActiveOrderIdsByRiderId(riderId);
        for (UUID orderId : orderIds) {
            publishAfterCommit(orderId);
        }
    }

    public void publishLatest(UUID orderId) {
        if (!hasSubscribers(orderId)) {
            return;
        }
        orderRepository.findTrackingSnapshot(orderId).ifPresent(this::publish);
    }

    private void publish(OrderTrackingEvent event) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(event.orderId());
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            if (!sendEvent(emitter, event)) {
                removeSubscriber(event.orderId(), emitter);
                emitter.complete();
            }
        }
    }

    private boolean sendEvent(SseEmitter emitter, OrderTrackingEvent event) {
        try {
            emitter.send(SseEmitter.event()
                    .name(EVENT_NAME)
                    .data(event, MediaType.APPLICATION_JSON));
            return true;
        } catch (IOException | IllegalStateException exception) {
            return false;
        }
    }

    private boolean hasSubscribers(UUID orderId) {
        CopyOnWriteArrayList<SseEmitter> list = subscribers.get(orderId);
        return list != null && !list.isEmpty();
    }

    private void removeSubscriber(UUID orderId, SseEmitter emitter) {
        subscribers.computeIfPresent(orderId, (key, list) -> {
            list.remove(emitter);
            return list.isEmpty() ? null : list;
        });
    }

    private void removeIfEmpty(UUID orderId, CopyOnWriteArrayList<SseEmitter> expected) {
        subscribers.computeIfPresent(orderId, (key, list) ->
                (list == expected && list.isEmpty()) ? null : list);
    }
}
