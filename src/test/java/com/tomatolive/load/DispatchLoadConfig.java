package com.tomatolive.load;

import java.net.URI;
import java.time.Duration;

public record DispatchLoadConfig(
        URI baseUrl,
        Duration workloadDuration,
        int riderCount,
        int riderCapacity,
        int orderCount,
        int concurrency) {

    public static final Duration DEFAULT_WORKLOAD_DURATION = Duration.ofSeconds(120);
    public static final int DEFAULT_RIDER_COUNT = 100;
    public static final int DEFAULT_RIDER_CAPACITY = 2;
    public static final int DEFAULT_ORDER_COUNT = 300;
    public static final int DEFAULT_CONCURRENCY = 16;

    public DispatchLoadConfig {
        if (baseUrl == null || baseUrl.getScheme() == null || baseUrl.getHost() == null) {
            throw new IllegalArgumentException("baseUrl must be a valid absolute HTTP(S) URI.");
        }
        String scheme = baseUrl.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("baseUrl scheme must be http or https.");
        }
        if (workloadDuration == null || workloadDuration.isZero() || workloadDuration.isNegative()) {
            throw new IllegalArgumentException("workloadDuration must be positive.");
        }
        if (riderCount <= 0) {
            throw new IllegalArgumentException("riderCount must be positive.");
        }
        if (riderCapacity < 1 || riderCapacity > 2) {
            throw new IllegalArgumentException("riderCapacity must be between 1 and 2.");
        }
        if (orderCount <= 0) {
            throw new IllegalArgumentException("orderCount must be positive.");
        }
        if (concurrency <= 0) {
            throw new IllegalArgumentException("concurrency must be positive.");
        }
    }

    public static DispatchLoadConfig defaultLocalConfig(URI baseUrl) {
        return new DispatchLoadConfig(
                baseUrl,
                DEFAULT_WORKLOAD_DURATION,
                DEFAULT_RIDER_COUNT,
                DEFAULT_RIDER_CAPACITY,
                DEFAULT_ORDER_COUNT,
                DEFAULT_CONCURRENCY);
    }

    public int totalInitialRiderCapacity() {
        return riderCount * riderCapacity;
    }
}
