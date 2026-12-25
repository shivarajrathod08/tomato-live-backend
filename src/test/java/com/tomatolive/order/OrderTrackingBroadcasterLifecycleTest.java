package com.tomatolive.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tomatolive.order.repository.OrderRepository;
import com.tomatolive.order.repository.OrderRepository.OrderTrackingSnapshot;
import com.tomatolive.order.service.EtaCalculator;
import com.tomatolive.order.service.OrderTrackingBroadcaster;
import com.tomatolive.shared.exception.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class OrderTrackingBroadcasterLifecycleTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-25T12:00:00Z"), ZoneOffset.UTC);

    @Test
    void implementsSmartLifecycleWithPhaseAfterWebServerGracefulShutdownSoItStopsFirst() {
        OrderRepository orderRepository = mock(OrderRepository.class);
        OrderTrackingBroadcaster broadcaster = new OrderTrackingBroadcaster(
                orderRepository, new EtaCalculator(), FIXED_CLOCK);

        assertThat(broadcaster).isInstanceOf(DisposableBean.class);
        SmartLifecycle lifecycle = requireSmartLifecycle(broadcaster);

        assertThat(lifecycle.getPhase()).isGreaterThan(WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE);
        assertThat(lifecycle.isAutoStartup()).isTrue();
        lifecycle.start();
        assertThat(lifecycle.isRunning()).isTrue();
        lifecycle.stop();
        assertThat(lifecycle.isRunning()).isFalse();
    }

    @Test
    void stopsAndCompletesActiveSubscribersBeforeWebServerGracefulShutdownPhase() {
        UUID orderId = UUID.randomUUID();
        OrderRepository orderRepository = mockOrderRepository(orderId);
        List<String> shutdownSequence = new ArrayList<>();

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(OrderRepository.class, () -> orderRepository);
            context.registerBean(OrderTrackingBroadcaster.class,
                    () -> new OrderTrackingBroadcaster(orderRepository, new EtaCalculator(), FIXED_CLOCK));
            context.registerBean("webServerGracefulShutdownProbe", SmartLifecycle.class,
                    () -> new ShutdownProbe(
                            WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE,
                            () -> shutdownSequence.add("web-server-graceful-shutdown")));
            context.refresh();

            OrderTrackingBroadcaster broadcaster = context.getBean(OrderTrackingBroadcaster.class);
            requireSmartLifecycle(broadcaster);
            SseEmitter emitter = broadcaster.subscribe(orderId);
            emitter.onCompletion(() -> shutdownSequence.add("sse-subscriber-completed"));

            context.close();
        }

        assertThat(shutdownSequence).containsExactly("sse-subscriber-completed", "web-server-graceful-shutdown");
    }

    @Test
    void completesAllSubscribersAcrossOrdersAndClearsRegistrationsOnLifecycleStop() {
        UUID orderA = UUID.randomUUID();
        UUID orderB = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        OrderRepository orderRepository = mock(OrderRepository.class);
        when(orderRepository.findTrackingSnapshot(orderA))
                .thenReturn(Optional.of(new OrderTrackingSnapshot(
                        orderA, "PLACED", null, null, null, null, 17.40, 78.50, 17.42, 78.52)));
        when(orderRepository.findTrackingSnapshot(orderB))
                .thenReturn(Optional.of(new OrderTrackingSnapshot(
                        orderB, "READY", null, null, null, null, 17.40, 78.50, 17.42, 78.52)));

        OrderTrackingBroadcaster broadcaster = new OrderTrackingBroadcaster(
                orderRepository, new EtaCalculator(), FIXED_CLOCK);
        SmartLifecycle lifecycle = requireSmartLifecycle(broadcaster);
        lifecycle.start();

        AtomicInteger completionsA1 = new AtomicInteger();
        AtomicInteger completionsA2 = new AtomicInteger();
        AtomicInteger completionsB1 = new AtomicInteger();
        broadcaster.subscribe(orderA).onCompletion(completionsA1::incrementAndGet);
        broadcaster.subscribe(orderA).onCompletion(completionsA2::incrementAndGet);
        broadcaster.subscribe(orderB).onCompletion(completionsB1::incrementAndGet);
        clearInvocations(orderRepository);

        lifecycle.stop();

        assertThat(completionsA1.get()).isEqualTo(1);
        assertThat(completionsA2.get()).isEqualTo(1);
        assertThat(completionsB1.get()).isEqualTo(1);

        broadcaster.publishLatest(orderA);
        broadcaster.publishAfterCommit(orderB);
        broadcaster.publishRiderLocationAfterCommit(riderId);
        verifyNoInteractions(orderRepository);
    }

    @Test
    void handlesRepeatedStopAndDestroyCallsIdempotently() throws Exception {
        UUID orderId = UUID.randomUUID();
        OrderRepository orderRepository = mockOrderRepository(orderId);
        OrderTrackingBroadcaster broadcaster = new OrderTrackingBroadcaster(orderRepository, new EtaCalculator(), FIXED_CLOCK);
        SmartLifecycle lifecycle = requireSmartLifecycle(broadcaster);
        lifecycle.start();

        AtomicInteger completions = new AtomicInteger();
        broadcaster.subscribe(orderId).onCompletion(completions::incrementAndGet);

        lifecycle.stop();
        lifecycle.stop();
        broadcaster.destroy();
        broadcaster.destroy();

        assertThat(completions.get()).isEqualTo(1);
        assertThat(lifecycle.isRunning()).isFalse();
    }

    @Test
    void completesRemainingSubscribersWhenOneCompletionCallbackFailsDuringStop() {
        UUID orderId = UUID.randomUUID();
        OrderRepository orderRepository = mockOrderRepository(orderId);
        OrderTrackingBroadcaster broadcaster = new OrderTrackingBroadcaster(orderRepository, new EtaCalculator(), FIXED_CLOCK);
        SmartLifecycle lifecycle = requireSmartLifecycle(broadcaster);
        lifecycle.start();

        AtomicInteger secondCompleted = new AtomicInteger();
        AtomicInteger thirdCompleted = new AtomicInteger();
        broadcaster.subscribe(orderId).onCompletion(() -> {
            throw new IllegalStateException("simulated callback failure");
        });
        broadcaster.subscribe(orderId).onCompletion(secondCompleted::incrementAndGet);
        broadcaster.subscribe(orderId).onCompletion(thirdCompleted::incrementAndGet);
        clearInvocations(orderRepository);

        lifecycle.stop();

        assertThat(secondCompleted.get()).isEqualTo(1);
        assertThat(thirdCompleted.get()).isEqualTo(1);
        broadcaster.publishLatest(orderId);
        verifyNoInteractions(orderRepository);
    }

    @Test
    void rejectsNewSubscriptionsAndIgnoresPublicationsAfterLifecycleStop() {
        UUID orderId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        OrderRepository orderRepository = mockOrderRepository(orderId);
        OrderTrackingBroadcaster broadcaster = new OrderTrackingBroadcaster(orderRepository, new EtaCalculator(), FIXED_CLOCK);
        SmartLifecycle lifecycle = requireSmartLifecycle(broadcaster);
        lifecycle.start();
        clearInvocations(orderRepository);

        lifecycle.stop();

        assertThatThrownBy(() -> broadcaster.subscribe(orderId))
                .isInstanceOf(ApiException.class)
                .satisfies(error -> {
                    ApiException apiException = (ApiException) error;
                    assertThat(apiException.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(apiException.getCode()).isEqualTo("SERVICE_SHUTTING_DOWN");
                });

        broadcaster.publishLatest(orderId);
        broadcaster.publishAfterCommit(orderId);
        broadcaster.publishRiderLocationAfterCommit(riderId);
        verifyNoInteractions(orderRepository);
    }

    @Test
    void preservesDisposableBeanShutdownContract() {
        UUID orderId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        OrderRepository orderRepository = mockOrderRepository(orderId);
        OrderTrackingBroadcaster broadcaster = new OrderTrackingBroadcaster(orderRepository, new EtaCalculator(), FIXED_CLOCK);

        AtomicInteger firstCompleted = new AtomicInteger();
        AtomicInteger secondCompleted = new AtomicInteger();
        broadcaster.subscribe(orderId).onCompletion(() -> {
            throw new IllegalStateException("simulated destroy callback failure");
        });
        broadcaster.subscribe(orderId).onCompletion(firstCompleted::incrementAndGet);
        broadcaster.subscribe(orderId).onCompletion(secondCompleted::incrementAndGet);
        clearInvocations(orderRepository);

        broadcaster.destroy();
        broadcaster.destroy();

        assertThat(firstCompleted.get()).isEqualTo(1);
        assertThat(secondCompleted.get()).isEqualTo(1);
        assertThatThrownBy(() -> broadcaster.subscribe(orderId))
                .isInstanceOf(ApiException.class)
                .satisfies(error -> {
                    ApiException apiException = (ApiException) error;
                    assertThat(apiException.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(apiException.getCode()).isEqualTo("SERVICE_SHUTTING_DOWN");
                });
        broadcaster.publishLatest(orderId);
        broadcaster.publishAfterCommit(orderId);
        broadcaster.publishRiderLocationAfterCommit(riderId);
        verifyNoInteractions(orderRepository);
    }

    private SmartLifecycle requireSmartLifecycle(OrderTrackingBroadcaster broadcaster) {
        assertThat(broadcaster)
                .as("OrderTrackingBroadcaster must implement SmartLifecycle to stop before web-server graceful shutdown")
                .isInstanceOf(SmartLifecycle.class);
        return (SmartLifecycle) broadcaster;
    }

    private OrderRepository mockOrderRepository(UUID orderId) {
        OrderRepository orderRepository = mock(OrderRepository.class);
        when(orderRepository.findTrackingSnapshot(orderId))
                .thenReturn(Optional.of(new OrderTrackingSnapshot(
                        orderId, "PLACED", null, null, null, null, 17.40, 78.50, 17.42, 78.52)));
        return orderRepository;
    }

    private static final class ShutdownProbe implements SmartLifecycle {

        private final int phase;
        private final Runnable onStop;
        private volatile boolean running;

        private ShutdownProbe(int phase, Runnable onStop) {
            this.phase = phase;
            this.onStop = onStop;
        }

        @Override
        public void start() {
            running = true;
        }

        @Override
        public void stop() {
            running = false;
            onStop.run();
        }

        @Override
        public void stop(Runnable callback) {
            stop();
            callback.run();
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public int getPhase() {
            return phase;
        }
    }
}
