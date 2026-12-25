package com.tomatolive.load;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.jdbc.core.JdbcTemplate;

public final class DispatchLoadRunner {

    private static final double BASE_LAT = 17.385;
    private static final double BASE_LNG = 78.4867;
    private static final int MAX_EVAL_BATCH = 50;
    private static final Duration HTTP_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration HTTP_REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(60);

    private final DispatchLoadConfig config;
    private final String webhookSecret;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final DispatchRecoveryObserver recoveryObserver;
    private final HttpClient httpClient;

    public DispatchLoadRunner(
            DispatchLoadConfig config,
            String webhookSecret,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            DispatchRecoveryObserver recoveryObserver) {
        validateLoopback(config.baseUrl());
        if (webhookSecret == null || webhookSecret.isBlank()) {
            throw new IllegalArgumentException("webhookSecret must not be blank.");
        }
        this.config = config;
        this.webhookSecret = webhookSecret;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.recoveryObserver = recoveryObserver == null ? new DispatchRecoveryObserver() : recoveryObserver;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(HTTP_CONNECT_TIMEOUT)
                .build();
    }

    public static void validateLoopback(URI uri) {
        String host = uri.getHost();
        if (host == null) {
            throw new IllegalArgumentException("Target host must not be null.");
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        if (!"127.0.0.1".equals(normalized) && !"localhost".equals(normalized) && !"::1".equals(normalized)) {
            throw new IllegalArgumentException("Local load harness allows loopback targets only.");
        }
    }

    public LoadRunOutcome runAndWriteReport(Path reportPath) throws IOException, InterruptedException {
        List<Actor> riders = new ArrayList<>(config.riderCount());
        List<RestaurantActor> restaurants = new ArrayList<>();
        List<Actor> customers = new ArrayList<>();
        bootstrapActors(riders, restaurants, customers);

        String runTag = UUID.randomUUID().toString();
        List<UUID> successfulOrderIds = Collections.synchronizedList(new ArrayList<>());
        List<Long> orderCreationLatencies = Collections.synchronizedList(new ArrayList<>());
        List<Long> dispatchLatencies = Collections.synchronizedList(new ArrayList<>());
        ConcurrentHashMap<UUID, Long> readyAtNanos = new ConcurrentHashMap<>();
        Set<UUID> dispatchLatencyRecorded = ConcurrentHashMap.newKeySet();
        Set<UUID> acceptedOrders = ConcurrentHashMap.newKeySet();
        Set<UUID> seenOffers = ConcurrentHashMap.newKeySet();
        AtomicInteger failedSubmissions = new AtomicInteger();
        AtomicInteger unresolvedSubmissions = new AtomicInteger();
        AtomicBoolean drainComplete = new AtomicBoolean();
        CountDownLatch submissionsDone = new CountDownLatch(config.orderCount());
        CountDownLatch drainLatch = new CountDownLatch(1);

        ScheduledExecutorService backgroundScheduler = Executors.newScheduledThreadPool(4);
        ExecutorService orderWorkers = Executors.newFixedThreadPool(config.concurrency());
        ScheduledExecutorService pacer = Executors.newSingleThreadScheduledExecutor();
        long workloadStartNanos = 0L;
        long workloadDurationMillis = 0L;
        long drainDurationMillis = 0L;

        try {
            refreshAllRiders(riders);
            backgroundScheduler.scheduleWithFixedDelay(
                    () -> refreshAllRiders(riders), 20, 20, TimeUnit.SECONDS);

            backgroundScheduler.scheduleWithFixedDelay(() -> {
                if (drainComplete.get()) {
                    return;
                }
                pollAndProcessRiders(
                        riders,
                        readyAtNanos,
                        dispatchLatencyRecorded,
                        dispatchLatencies,
                        seenOffers,
                        acceptedOrders);
                if (submissionsDone.getCount() == 0) {
                    DispatchLoadInvariantVerifier.OrderStateSnapshot currentState =
                            DispatchLoadInvariantVerifier.snapshotOrderStates(jdbcTemplate);
                    if (DispatchLoadReportCalculator.isDrainComplete(currentState)) {
                        drainComplete.set(true);
                        drainLatch.countDown();
                    }
                }
            }, 500, 500, TimeUnit.MILLISECONDS);

            long spanMillis = config.workloadDuration().toMillis();
            double stepMillis = config.orderCount() <= 1
                    ? 0.0
                    : (double) spanMillis / (config.orderCount() - 1);

            workloadStartNanos = System.nanoTime();
            for (int i = 0; i < config.orderCount(); i++) {
                final int index = i;
                long delayMillis = Math.round(i * stepMillis);
                pacer.schedule(() -> orderWorkers.submit(() -> {
                    try {
                        submitOrderJourney(
                                index,
                                runTag,
                                restaurants.get(index % restaurants.size()),
                                customers.get(index % customers.size()),
                                successfulOrderIds,
                                orderCreationLatencies,
                                readyAtNanos,
                                failedSubmissions,
                                unresolvedSubmissions);
                    } finally {
                        submissionsDone.countDown();
                    }
                }), delayMillis, TimeUnit.MILLISECONDS);
            }

            long submitWaitSeconds = config.workloadDuration().toSeconds() + 60;
            boolean allSubmitted = submissionsDone.await(submitWaitSeconds, TimeUnit.SECONDS);
            if (!allSubmitted) {
                unresolvedSubmissions.addAndGet((int) submissionsDone.getCount());
            }
            workloadDurationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - workloadStartNanos);

            long drainStartNanos = System.nanoTime();
            DispatchLoadInvariantVerifier.OrderStateSnapshot afterSubmitState =
                    DispatchLoadInvariantVerifier.snapshotOrderStates(jdbcTemplate);
            if (DispatchLoadReportCalculator.isDrainComplete(afterSubmitState)) {
                drainComplete.set(true);
                drainLatch.countDown();
            } else {
                drainLatch.await(DRAIN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                drainComplete.set(true);
            }
            drainDurationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - drainStartNanos);
        } finally {
            pacer.shutdownNow();
            orderWorkers.shutdown();
            orderWorkers.awaitTermination(15, TimeUnit.SECONDS);
            backgroundScheduler.shutdownNow();
            backgroundScheduler.awaitTermination(10, TimeUnit.SECONDS);
        }

        DispatchLoadInvariantVerifier.InvariantResult invariants = DispatchLoadInvariantVerifier.verify(jdbcTemplate);
        DispatchLoadInvariantVerifier.OrderStateSnapshot finalState =
                DispatchLoadInvariantVerifier.snapshotOrderStates(jdbcTemplate);
        DispatchRecoveryObserver.RecoveryMetrics recoveryMetrics = recoveryObserver.snapshot();
        int dispatchOfferCount = countSql("SELECT COUNT(*) FROM dispatch_offers");
        int acceptedAssignmentCount = countSql("SELECT COUNT(*) FROM dispatch_offers WHERE status = 'ACCEPTED'");

        DispatchLoadReport report = DispatchLoadReportCalculator.calculate(
                config.orderCount(),
                successfulOrderIds,
                failedSubmissions.get(),
                unresolvedSubmissions.get(),
                workloadDurationMillis,
                drainDurationMillis,
                orderCreationLatencies,
                dispatchLatencies,
                dispatchOfferCount,
                acceptedAssignmentCount,
                finalState,
                recoveryMetrics,
                invariants);

        LoadRunOutcome outcome = new LoadRunOutcome(
                report,
                unresolvedSubmissions.get(),
                invariants.conflictingPendingOffers(),
                invariants.duplicatePendingOrderRiderPairs(),
                invariants.cancelledOrdersDispatched(),
                report.overallPassed());

        Files.createDirectories(reportPath.getParent());
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(reportPath.toFile(), outcome);
        return outcome;
    }

    private void bootstrapActors(
            List<Actor> riders,
            List<RestaurantActor> restaurants,
            List<Actor> customers) throws IOException, InterruptedException {
        int remainingRiders = config.riderCount();
        int desiredRestaurants = 5;
        int desiredCustomers = 10;
        boolean firstBatch = true;
        while (remainingRiders > 0) {
            int riderBatch = Math.min(MAX_EVAL_BATCH, remainingRiders);
            int restBatch = firstBatch ? desiredRestaurants : 0;
            int custBatch = firstBatch ? desiredCustomers : 0;
            String body = """
                    {"riders":%d,"restaurants":%d,"customers":%d,"near":{"lat":%s,"lng":%s},"rider_capacity":%d}
                    """.formatted(riderBatch, restBatch, custBatch, BASE_LAT, BASE_LNG, config.riderCapacity());
            HttpResponse<String> response = sendJson("POST", "/api/eval/actors", body, null, null);
            if (response.statusCode() != 201) {
                throw new IllegalStateException("Actor bootstrap failed with HTTP " + response.statusCode());
            }
            JsonNode json = objectMapper.readTree(response.body());
            for (JsonNode node : json.get("riders")) {
                riders.add(new Actor(UUID.fromString(node.get("id").asText()), node.get("token").asText()));
            }
            for (JsonNode node : json.get("restaurants")) {
                UUID restaurantId = UUID.fromString(node.get("id").asText());
                UUID menuItemId = jdbcTemplate.queryForObject(
                        "SELECT id FROM menu_items WHERE restaurant_id = ? AND available = TRUE ORDER BY id LIMIT 1",
                        UUID.class,
                        restaurantId);
                restaurants.add(new RestaurantActor(restaurantId, node.get("token").asText(), menuItemId));
            }
            for (JsonNode node : json.get("customers")) {
                customers.add(new Actor(UUID.fromString(node.get("id").asText()), node.get("token").asText()));
            }
            remainingRiders -= riderBatch;
            firstBatch = false;
        }
    }

    private void refreshAllRiders(List<Actor> riders) {
        for (int i = 0; i < riders.size(); i++) {
            Actor rider = riders.get(i);
            double offset = (i % 10) * 0.0005;
            String body = "{\"lat\":" + (BASE_LAT + offset) + ",\"lng\":" + (BASE_LNG + offset) + "}";
            try {
                sendJson("POST", "/api/riders/" + rider.id() + "/location", body, rider.token(), null);
            } catch (IOException | InterruptedException exception) {
                if (exception instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void pollAndProcessRiders(
            List<Actor> riders,
            ConcurrentHashMap<UUID, Long> readyAtNanos,
            Set<UUID> dispatchLatencyRecorded,
            List<Long> dispatchLatencies,
            Set<UUID> seenOffers,
            Set<UUID> acceptedOrders) {
        for (Actor rider : riders) {
            try {
                HttpResponse<String> offersResp = sendJson(
                        "GET", "/api/riders/" + rider.id() + "/offers", null, rider.token(), null);
                if (offersResp.statusCode() != 200) {
                    continue;
                }
                JsonNode offers = objectMapper.readTree(offersResp.body()).get("offers");
                if (offers == null || !offers.isArray()) {
                    continue;
                }
                for (JsonNode offer : offers) {
                    UUID offerId = UUID.fromString(offer.get("offer_id").asText());
                    UUID orderId = UUID.fromString(offer.get("order_id").asText());
                    if (seenOffers.add(offerId)) {
                        Long readyNanos = readyAtNanos.get(orderId);
                        if (readyNanos != null && dispatchLatencyRecorded.add(orderId)) {
                            dispatchLatencies.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - readyNanos));
                        }
                    }
                    HttpResponse<String> acceptResp = sendJson(
                            "POST",
                            "/api/riders/" + rider.id() + "/offers/" + offerId + "/accept",
                            null,
                            rider.token(),
                            null);
                    if (acceptResp.statusCode() == 200) {
                        acceptedOrders.add(orderId);
                        sendJson("POST", "/api/orders/" + orderId + "/status",
                                "{\"status\":\"PICKED_UP\"}", rider.token(), null);
                        sendJson("POST", "/api/orders/" + orderId + "/status",
                                "{\"status\":\"DELIVERED\"}", rider.token(), null);
                    }
                }
            } catch (IOException | InterruptedException exception) {
                if (exception instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void submitOrderJourney(
            int index,
            String runTag,
            RestaurantActor restaurant,
            Actor customer,
            List<UUID> successfulOrderIds,
            List<Long> orderCreationLatencies,
            ConcurrentHashMap<UUID, Long> readyAtNanos,
            AtomicInteger failedSubmissions,
            AtomicInteger unresolvedSubmissions) {
        String idempotencyKey = "load-" + runTag + "-" + index;
        String orderBody = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": %s,
                  "deliveryLongitude": %s,
                  "items": [{"menuItemId": "%s", "quantity": 1}]
                }
                """.formatted(restaurant.id(), BASE_LAT + 0.01, BASE_LNG + 0.01, restaurant.menuItemId());

        long startNanos = System.nanoTime();
        HttpResponse<String> orderResp = null;
        try {
            orderResp = sendJson("POST", "/api/orders", orderBody, customer.token(), idempotencyKey);
        } catch (IOException ambiguous) {
            try {
                orderResp = sendJson("POST", "/api/orders", orderBody, customer.token(), idempotencyKey);
            } catch (IOException | InterruptedException retryFailure) {
                if (retryFailure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                unresolvedSubmissions.incrementAndGet();
                return;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            unresolvedSubmissions.incrementAndGet();
            return;
        }

        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        if (orderResp.statusCode() != 201) {
            failedSubmissions.incrementAndGet();
            return;
        }

        try {
            JsonNode orderJson = objectMapper.readTree(orderResp.body());
            UUID orderId = UUID.fromString(orderJson.get("id").asText());
            BigDecimal totalAmount = new BigDecimal(orderJson.get("total").asText());
            successfulOrderIds.add(orderId);
            orderCreationLatencies.add(elapsedMillis);

            byte[] webhookBody = ("""
                    {"id":"evt_load_%s_%d","type":"payment.succeeded","data":{"order_id":"%s","amount":%s}}
                    """.formatted(runTag, index, orderId, totalAmount.toPlainString()))
                    .getBytes(StandardCharsets.UTF_8);
            HttpResponse<String> webhookResp = sendSignedWebhook(webhookBody);
            if (webhookResp.statusCode() != 200) {
                return;
            }

            HttpResponse<String> acceptResp = sendJson(
                    "POST", "/api/orders/" + orderId + "/status",
                    "{\"status\":\"ACCEPTED\"}", restaurant.token(), null);
            if (acceptResp.statusCode() != 200) {
                return;
            }
            HttpResponse<String> readyResp = sendJson(
                    "POST", "/api/orders/" + orderId + "/status",
                    "{\"status\":\"READY\"}", restaurant.token(), null);
            if (readyResp.statusCode() == 200) {
                readyAtNanos.put(orderId, System.nanoTime());
            }
        } catch (IOException | InterruptedException exception) {
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private HttpResponse<String> sendJson(
            String method,
            String path,
            String body,
            String token,
            String idempotencyKey) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(config.baseUrl().resolve(path))
                .timeout(HTTP_REQUEST_TIMEOUT)
                .header("Content-Type", "application/json");
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        builder.method(method, publisher);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> sendSignedWebhook(byte[] rawBody) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(config.baseUrl().resolve("/api/payments/webhook"))
                .timeout(HTTP_REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("X-Signature", signWebhook(rawBody))
                .POST(HttpRequest.BodyPublishers.ofByteArray(rawBody))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String signWebhook(byte[] rawBody) {
        long timestamp = Instant.now().getEpochSecond();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to sign webhook request.");
        }
    }

    private int countSql(String sql) {
        Integer result = jdbcTemplate.queryForObject(sql, Integer.class);
        return result == null ? 0 : result;
    }

    private record Actor(UUID id, String token) {
    }

    private record RestaurantActor(UUID id, String token, UUID menuItemId) {
    }

    public record LoadRunOutcome(
            DispatchLoadReport report,
            int unresolvedSubmissions,
            int conflictingPendingOffers,
            int duplicatePendingOrderRiderPairs,
            int cancelledOrdersDispatched,
            boolean overallPassed) {
    }
}
