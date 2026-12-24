package com.tomatolive.dispatch.worker;

import com.tomatolive.dispatch.service.DispatchService;
import com.tomatolive.shared.messaging.DispatchStreamConsumer;
import com.tomatolive.shared.messaging.OutboxDispatchPublisher;
import com.tomatolive.shared.messaging.RedisStreamClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
@ConditionalOnProperty(name = "tomato.workers.enabled", havingValue = "true")
public class DispatchWorkerConfiguration {

    @Bean
    DispatchStreamConsumer dispatchStreamConsumer(RedisStreamClient redisStreamClient) {
        return new DispatchStreamConsumer(redisStreamClient);
    }

    @Bean(name = "dispatchWorkerTaskScheduler", destroyMethod = "shutdown")
    ThreadPoolTaskScheduler dispatchWorkerTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(3);
        scheduler.setThreadNamePrefix("dispatch-worker-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);
        scheduler.initialize();
        return scheduler;
    }

    @Bean
    DispatchWorkerScheduler dispatchWorkerScheduler(
            OutboxDispatchPublisher outboxDispatchPublisher,
            DispatchStreamConsumer dispatchStreamConsumer,
            DispatchService dispatchService,
            @Qualifier("dispatchWorkerTaskScheduler") TaskScheduler taskScheduler,
            DispatchWorkerProperties properties) {
        return new DispatchWorkerScheduler(
                outboxDispatchPublisher,
                dispatchStreamConsumer,
                dispatchService,
                taskScheduler,
                properties.toConfig());
    }
}
