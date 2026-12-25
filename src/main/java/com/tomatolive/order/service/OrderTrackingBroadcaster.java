package com.tomatolive.order.service;

import com.tomatolive.order.dto.OrderTrackingEvent;
import com.tomatolive.order.repository.OrderRepository;
import com.tomatolive.order.repository.OrderRepository.OrderTrackingSnapshot;
import com.tomatolive.order.service.EtaCalculator.EtaEstimate;
import com.tomatolive.shared.exception.ApiException;
import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class OrderTrackingBroadcaster implements SmartLifecycle, DisposableBean {

    private static final String EVENT_NAME = "order-tracking";
    private static final long SSE_TIMEOUT_MILLIS = 300_000L;
    private static final int MAX_SUBSCRIBERS_PER_ORDER = 50;
    private static final int LIFECYCLE_PHASE = WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE + 1;

    private final OrderRepository orderRepository;
    private final EtaCalculator etaCalculator;
    private final Clock clock;
    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<TrackingSseEmitter>> subscribers =
            new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean shuttingDown = new AtomicBoolean();

    public OrderTrackingBroadcaster(
            OrderRepository orderRepository,
            EtaCalculator etaCalculator,
            Clock clock) {
        this.orderRepository = orderRepository;
        this.etaCalculator = etaCalculator;
        this.clock = clock;
    }

    public SseEmitter subscribe(UUID orderId) {
        if (shuttingDown.get()) {
            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "SERVICE_SHUTTING_DOWN",
                    "Order tracking stream is shutting down.");
        }
        OrderTrackingEvent initialSnapshot = orderRepository.findTrackingSnapshot(orderId)
                .map(this::toTrackingEvent)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found."));

        TrackingSseEmitter emitter = new TrackingSseEmitter(SSE_TIMEOUT_MILLIS);
        CopyOnWriteArrayList<TrackingSseEmitter> list = subscribers.compute(orderId, (key, existing) -> {
            if (shuttingDown.get()) {
                throw new ApiException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "SERVICE_SHUTTING_DOWN",
                        "Order tracking stream is shutting down.");
            }
            CopyOnWriteArrayList<TrackingSseEmitter> target = existing == null ? new CopyOnWriteArrayList<>() : existing;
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
        if (shuttingDown.get() || !hasSubscribers(orderId)) {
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
        if (shuttingDown.get() || subscribers.isEmpty()) {
            return;
        }
        List<UUID> orderIds = orderRepository.findActiveOrderIdsByRiderId(riderId);
        for (UUID orderId : orderIds) {
            publishAfterCommit(orderId);
        }
    }

    public void publishLatest(UUID orderId) {
        if (shuttingDown.get() || !hasSubscribers(orderId)) {
            return;
        }
        orderRepository.findTrackingSnapshot(orderId)
                .map(this::toTrackingEvent)
                .ifPresent(this::publish);
    }

    private OrderTrackingEvent toTrackingEvent(OrderTrackingSnapshot snapshot) {
        EtaEstimate eta = etaCalculator.calculate(
                snapshot.status(),
                snapshot.riderId(),
                snapshot.riderLat(),
                snapshot.riderLng(),
                snapshot.locationUpdatedAt(),
                snapshot.restaurantLat(),
                snapshot.restaurantLng(),
                snapshot.deliveryLat(),
                snapshot.deliveryLng(),
                clock.instant());
        return new OrderTrackingEvent(
                snapshot.orderId(),
                snapshot.status(),
                snapshot.riderId(),
                snapshot.riderLat(),
                snapshot.riderLng(),
                snapshot.locationUpdatedAt(),
                eta.etaMinutes(),
                eta.available());
    }

    @Override
    public void start() {
        if (!shuttingDown.get()) {
            running.set(true);
        }
    }

    @Override
    public void stop() {
        shutdown();
    }

    @Override
    public void stop(Runnable callback) {
        try {
            shutdown();
        } finally {
            if (callback != null) {
                callback.run();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    @Override
    public int getPhase() {
        return LIFECYCLE_PHASE;
    }

    @Override
    public void destroy() {
        shutdown();
    }

    private void shutdown() {
        shuttingDown.set(true);
        running.set(false);
        List<TrackingSseEmitter> activeEmitters = new ArrayList<>();
        for (UUID orderId : List.copyOf(subscribers.keySet())) {
            CopyOnWriteArrayList<TrackingSseEmitter> list = subscribers.remove(orderId);
            if (list != null) {
                activeEmitters.addAll(list);
                list.clear();
            }
        }
        for (TrackingSseEmitter emitter : activeEmitters) {
            emitter.completeForShutdown();
        }
    }

    private void publish(OrderTrackingEvent event) {
        if (shuttingDown.get()) {
            return;
        }
        CopyOnWriteArrayList<TrackingSseEmitter> list = subscribers.get(event.orderId());
        if (list == null || list.isEmpty()) {
            return;
        }
        for (TrackingSseEmitter emitter : list) {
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
        CopyOnWriteArrayList<TrackingSseEmitter> list = subscribers.get(orderId);
        return list != null && !list.isEmpty();
    }

    private void removeSubscriber(UUID orderId, TrackingSseEmitter emitter) {
        subscribers.computeIfPresent(orderId, (key, list) -> {
            list.remove(emitter);
            return list.isEmpty() ? null : list;
        });
    }

    private void removeIfEmpty(UUID orderId, CopyOnWriteArrayList<TrackingSseEmitter> expected) {
        subscribers.computeIfPresent(orderId, (key, list) ->
                (list == expected && list.isEmpty()) ? null : list);
    }

    private static final class TrackingSseEmitter extends SseEmitter {

        private final List<Runnable> completionCallbacks = new CopyOnWriteArrayList<>();

        private TrackingSseEmitter(long timeout) {
            super(timeout);
        }

        @Override
        public synchronized void onCompletion(Runnable callback) {
            if (callback == null) {
                return;
            }
            AtomicBoolean executed = new AtomicBoolean();
            Runnable runOnce = () -> {
                if (executed.compareAndSet(false, true)) {
                    callback.run();
                }
            };
            completionCallbacks.add(runOnce);
            super.onCompletion(runOnce);
        }

        private void completeForShutdown() {
            try {
                super.complete();
            } catch (RuntimeException ignored) {
            }
            for (Runnable callback : completionCallbacks) {
                try {
                    callback.run();
                } catch (RuntimeException ignored) {
                }
            }
        }
    }
}
