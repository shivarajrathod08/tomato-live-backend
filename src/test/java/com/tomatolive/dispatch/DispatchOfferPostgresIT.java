package com.tomatolive.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.tomatolive.dispatch.service.DispatchService;
import com.tomatolive.shared.messaging.RedisStreamConstants;
import com.tomatolive.shared.messaging.StreamEventMessage;
import com.tomatolive.shared.messaging.StreamEventRecord;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import com.tomatolive.shared.persistence.OutboxEventRecord;
import com.tomatolive.shared.persistence.OutboxEventRepository;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@Tag("postgres")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=" + DispatchOfferPostgresIT.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "tomato.dispatch.max-radius-meters=5000",
                "spring.flyway.enabled=true"
        })
@Import(DispatchOfferPostgresIT.MutableClockConfiguration.class)
class DispatchOfferPostgresIT {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final Instant BASE_INSTANT = Instant.parse("2026-12-24T15:00:00Z");
    private static final double RESTAURANT_LAT = 17.400;
    private static final double RESTAURANT_LNG = 78.500;
    private static final Duration OFFER_TTL = Duration.ofSeconds(30);

    static class MutableClock extends Clock {

        private final AtomicReference<Instant> current = new AtomicReference<>(BASE_INSTANT);

        void setInstant(Instant instant) {
            current.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @TestConfiguration
    static class MutableClockConfiguration {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock();
        }
    }

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        String url = IdentitySchemaPostgresIT.validateTestDbUrl(requireEnv("TEST_DB_URL"));
        String username = requireEnv("TEST_DB_USERNAME");
        String password = requireEnv("TEST_DB_PASSWORD");

        registry.add("tomato.database.url", () -> url);
        registry.add("tomato.database.username", () -> username);
        registry.add("tomato.database.password", () -> password);
    }

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MutableClock clock;

    private UUID restaurantUserId;
    private UUID restaurantId;
    private UUID customerId;

    @BeforeEach
    void seedBaseIdentities() {
        cleanTables();
        clock.setInstant(BASE_INSTANT);

        restaurantUserId = UUID.randomUUID();
        restaurantId = UUID.randomUUID();
        UUID customerUserId = UUID.randomUUID();
        customerId = UUID.randomUUID();

        insertUser(restaurantUserId, "dispatch-restaurant@example.com", "RESTAURANT");
        insertUser(customerUserId, "dispatch-customer@example.com", "CUSTOMER");

        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude) VALUES (?, ?, ?, ?, ?)",
                restaurantId,
                restaurantUserId,
                "Dispatch Kitchen",
                RESTAURANT_LAT,
                RESTAURANT_LNG);
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name) VALUES (?, ?, ?)",
                customerId,
                customerUserId,
                "Dispatch Customer");
    }

    @AfterEach
    void cleanTables() {
        jdbcTemplate.execute("DELETE FROM rider_assignments");
        jdbcTemplate.execute("DELETE FROM dispatch_offers");
        jdbcTemplate.execute("DELETE FROM outbox_events");
        jdbcTemplate.execute("DELETE FROM payment_webhook_events");
        jdbcTemplate.execute("DELETE FROM payments");
        jdbcTemplate.execute("DELETE FROM order_status_history");
        jdbcTemplate.execute("DELETE FROM order_items");
        jdbcTemplate.execute("DELETE FROM orders");
        jdbcTemplate.execute("DELETE FROM riders");
        jdbcTemplate.execute("DELETE FROM customers");
        jdbcTemplate.execute("DELETE FROM restaurants");
        jdbcTemplate.execute("DELETE FROM users");
    }

    @Test
    void readinessHttpRequestQueuesOutboxWithoutCreatingOfferAndStreamEventDispatchesNearestEligibleRider()
            throws Exception {
        UUID orderId = insertOrder("ACCEPTED", "SUCCEEDED");
        UUID unavailableRider = seedRider("unavail@example.com", "Unavailable", true, 0, 0, 2, 17.4005, 78.500, BASE_INSTANT);
        jdbcTemplate.update("UPDATE riders SET available = FALSE WHERE id = ?", unavailableRider);
        seedRider("stale@example.com", "Stale", true, 0, 0, 2, 17.4006, 78.500, BASE_INSTANT.minusSeconds(61));
        seedRider("full@example.com", "Full", true, 2, 0, 2, 17.4007, 78.500, BASE_INSTANT);
        UUID nearestEligible = seedRider("near@example.com", "Near", true, 0, 0, 2, 17.402, 78.500, BASE_INSTANT);
        seedRider("far@example.com", "Far", true, 0, 0, 2, 17.410, 78.500, BASE_INSTANT);
        seedRider("outside@example.com", "Outside", true, 0, 0, 2, 17.500, 78.500, BASE_INSTANT);

        String restaurantToken = signJwt(restaurantUserId, "RESTAURANT");
        ResponseEntity<String> readyResponse = exchange(
                HttpMethod.POST, "/api/orders/" + orderId + "/ready", restaurantToken);
        assertThat(readyResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(countOffersForOrder(orderId)).isZero();

        dispatchService.handleStreamEvent(streamRecord(orderId, "ORDER_PAYMENT_SUCCEEDED"));
        assertThat(countOffersForOrder(orderId)).isZero();

        dispatchService.handleStreamEvent(streamRecord(orderId, "ORDER_READY_FOR_DISPATCH"));

        Map<String, Object> offer = jdbcTemplate.queryForMap(
                "SELECT rider_id, status, distance_meters, created_at, expires_at FROM dispatch_offers WHERE order_id = ?",
                orderId);
        assertThat(offer.get("rider_id")).isEqualTo(nearestEligible);
        assertThat(offer.get("status")).isEqualTo("PENDING");
        assertThat((BigDecimal) offer.get("distance_meters")).isPositive();
        Instant createdAt = ((Timestamp) offer.get("created_at")).toInstant();
        Instant expiresAt = ((Timestamp) offer.get("expires_at")).toInstant();
        assertThat(createdAt).isEqualTo(BASE_INSTANT);
        assertThat(expiresAt).isEqualTo(BASE_INSTANT.plus(OFFER_TTL));
        assertThat(riderReservedOffers(nearestEligible)).isEqualTo(1);
    }

    @Test
    void listsOnlyUnexpiredPendingOffersInEvaluatorJsonFormatAndEnforcesOwnership() throws Exception {
        UUID orderActive = insertOrder("READY", "SUCCEEDED");
        UUID orderExpired = insertOrder("READY", "SUCCEEDED");
        UUID orderRejected = insertOrder("READY", "SUCCEEDED");

        RiderFixture riderA = seedRiderFixture("list-a@example.com", 2, 17.402, 78.500, BASE_INSTANT);
        RiderFixture riderB = seedRiderFixture("list-b@example.com", 2, 17.403, 78.500, BASE_INSTANT);

        UUID activeOfferId = insertOffer(orderActive, riderA.riderId(), "PENDING", BASE_INSTANT, BASE_INSTANT.plus(OFFER_TTL));
        insertOffer(orderExpired, riderA.riderId(), "PENDING", BASE_INSTANT.minusSeconds(31), BASE_INSTANT.minusSeconds(1));
        insertOffer(orderRejected, riderA.riderId(), "REJECTED", BASE_INSTANT, BASE_INSTANT.plus(OFFER_TTL));

        String tokenA = signJwt(riderA.userId(), "RIDER");
        ResponseEntity<String> ownList = exchange(HttpMethod.GET, "/api/riders/" + riderA.riderId() + "/offers", tokenA);
        assertThat(ownList.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode json = objectMapper.readTree(ownList.getBody());
        JsonNode offers = json.get("offers");
        assertThat(offers).hasSize(1);
        assertThat(offers.get(0).get("offer_id").asText()).isEqualTo(activeOfferId.toString());
        assertThat(offers.get(0).get("order_id").asText()).isEqualTo(orderActive.toString());

        ResponseEntity<String> crossRider = exchange(HttpMethod.GET, "/api/riders/" + riderB.riderId() + "/offers", tokenA);
        assertError(crossRider, HttpStatus.FORBIDDEN, "FORBIDDEN");

        ResponseEntity<String> missingRider = exchange(HttpMethod.GET, "/api/riders/" + UUID.randomUUID() + "/offers", tokenA);
        assertError(missingRider, HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND");

        UUID orphanUserId = UUID.randomUUID();
        insertUser(orphanUserId, "orphan-offers@example.com", "RIDER");
        ResponseEntity<String> orphanResponse = exchange(
                HttpMethod.GET, "/api/riders/" + riderA.riderId() + "/offers", signJwt(orphanUserId, "RIDER"));
        assertError(orphanResponse, HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND");
    }

    @Test
    void acceptsValidOfferAtomicallyAndMovesReservationToActiveAssignment() throws Exception {
        UUID orderId = insertOrder("READY", "SUCCEEDED");
        RiderFixture rider = seedRiderFixture("accept-ok@example.com", 2, 17.402, 78.500, BASE_INSTANT);
        assertThat(dispatchService.dispatchOrder(orderId)).isTrue();
        UUID offerId = singleOfferIdForOrder(orderId);
        assertThat(riderReservedOffers(rider.riderId())).isEqualTo(1);
        assertThat(riderActiveAssignments(rider.riderId())).isZero();

        clock.setInstant(BASE_INSTANT.plusSeconds(10));
        String token = signJwt(rider.userId(), "RIDER");
        ResponseEntity<String> accept = exchange(
                HttpMethod.POST, "/api/riders/" + rider.riderId() + "/offers/" + offerId + "/accept", token);
        assertThat(accept.getStatusCode()).isEqualTo(HttpStatus.OK);

        Map<String, Object> offer = jdbcTemplate.queryForMap(
                "SELECT status, responded_at FROM dispatch_offers WHERE id = ?", offerId);
        assertThat(offer.get("status")).isEqualTo("ACCEPTED");
        assertThat(((Timestamp) offer.get("responded_at")).toInstant()).isEqualTo(BASE_INSTANT.plusSeconds(10));

        Map<String, Object> assignment = jdbcTemplate.queryForMap(
                "SELECT order_id, rider_id, offer_id, status FROM rider_assignments WHERE offer_id = ?", offerId);
        assertThat(assignment.get("order_id")).isEqualTo(orderId);
        assertThat(assignment.get("rider_id")).isEqualTo(rider.riderId());
        assertThat(assignment.get("status")).isEqualTo("ACTIVE");

        assertThat(riderReservedOffers(rider.riderId())).isZero();
        assertThat(riderActiveAssignments(rider.riderId())).isEqualTo(1);

        ResponseEntity<String> listAfter = exchange(HttpMethod.GET, "/api/riders/" + rider.riderId() + "/offers", token);
        assertThat(objectMapper.readTree(listAfter.getBody()).get("offers")).isEmpty();
    }

    @Test
    void rejectsAcceptAfterThirtySecondExpiryEvenBeforeExpiryWorkerRuns() throws Exception {
        UUID orderId = insertOrder("READY", "SUCCEEDED");
        RiderFixture rider = seedRiderFixture("accept-expired@example.com", 2, 17.402, 78.500, BASE_INSTANT);
        assertThat(dispatchService.dispatchOrder(orderId)).isTrue();
        UUID offerId = singleOfferIdForOrder(orderId);

        clock.setInstant(BASE_INSTANT.plus(OFFER_TTL));
        String token = signJwt(rider.userId(), "RIDER");
        ResponseEntity<String> accept = exchange(
                HttpMethod.POST, "/api/riders/" + rider.riderId() + "/offers/" + offerId + "/accept", token);

        assertError(accept, HttpStatus.CONFLICT, "OFFER_EXPIRED");
        assertThat(countAssignmentsForOrder(orderId)).isZero();
        assertThat(riderActiveAssignments(rider.riderId())).isZero();
    }

    @Test
    void enforcesOfferAcceptanceOwnershipAndMissingResourceErrors() throws Exception {
        UUID orderId = insertOrder("READY", "SUCCEEDED");
        RiderFixture riderA = seedRiderFixture("own-a@example.com", 2, 17.402, 78.500, BASE_INSTANT);
        RiderFixture riderB = seedRiderFixture("own-b@example.com", 2, 17.403, 78.500, BASE_INSTANT);
        assertThat(dispatchService.dispatchOrder(orderId)).isTrue();
        UUID offerId = singleOfferIdForOrder(orderId);

        String tokenA = signJwt(riderA.userId(), "RIDER");
        String tokenB = signJwt(riderB.userId(), "RIDER");

        assertError(
                exchange(HttpMethod.POST, "/api/riders/" + riderB.riderId() + "/offers/" + offerId + "/accept", tokenB),
                HttpStatus.FORBIDDEN,
                "FORBIDDEN");
        assertError(
                exchange(HttpMethod.POST, "/api/riders/" + riderB.riderId() + "/offers/" + offerId + "/accept", tokenA),
                HttpStatus.FORBIDDEN,
                "FORBIDDEN");
        assertError(
                exchange(HttpMethod.POST, "/api/riders/" + riderA.riderId() + "/offers/" + UUID.randomUUID() + "/accept", tokenA),
                HttpStatus.NOT_FOUND,
                "OFFER_NOT_FOUND");
        assertError(
                exchange(HttpMethod.POST, "/api/riders/" + UUID.randomUUID() + "/offers/" + offerId + "/accept", tokenA),
                HttpStatus.NOT_FOUND,
                "RIDER_NOT_FOUND");

        UUID orphanUserId = UUID.randomUUID();
        insertUser(orphanUserId, "orphan-accept@example.com", "RIDER");
        assertError(
                exchange(HttpMethod.POST, "/api/riders/" + riderA.riderId() + "/offers/" + offerId + "/accept",
                        signJwt(orphanUserId, "RIDER")),
                HttpStatus.NOT_FOUND,
                "RIDER_NOT_FOUND");

        assertThat(countAssignmentsForOrder(orderId)).isZero();
        assertThat(riderReservedOffers(riderA.riderId())).isEqualTo(1);
    }

    @Test
    void expiresPendingOfferReleasesReservationAndReassignsToNextEligibleRider() {
        UUID orderId = insertOrder("READY", "SUCCEEDED");
        UUID riderA = seedRider("exp-a@example.com", "Exp A", true, 0, 0, 2, 17.402, 78.500, BASE_INSTANT);
        UUID riderB = seedRider("exp-b@example.com", "Exp B", true, 0, 0, 2, 17.405, 78.500, BASE_INSTANT);
        assertThat(dispatchService.dispatchOrder(orderId)).isTrue();
        UUID offerA = singleOfferIdForOrder(orderId);
        assertThat(offerRiderId(offerA)).isEqualTo(riderA);
        assertThat(riderReservedOffers(riderA)).isEqualTo(1);

        clock.setInstant(BASE_INSTANT.plus(OFFER_TTL));
        jdbcTemplate.update(
                "UPDATE riders SET location_updated_at = ? WHERE id IN (?, ?)",
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC),
                riderA,
                riderB);

        int expiredCount = dispatchService.expirePendingOffers();
        assertThat(expiredCount).isEqualTo(1);
        assertThat(offerStatus(offerA)).isEqualTo("EXPIRED");
        assertThat(riderReservedOffers(riderA)).isZero();

        Map<String, Object> reassigned = jdbcTemplate.queryForMap(
                "SELECT rider_id, status, expires_at FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'",
                orderId);
        assertThat(reassigned.get("rider_id")).isEqualTo(riderB);
        assertThat(((Timestamp) reassigned.get("expires_at")).toInstant()).isEqualTo(clock.instant().plus(OFFER_TTL));
        assertThat(riderReservedOffers(riderB)).isEqualTo(1);
    }

    @Test
    void rejectsPendingOfferReleasesReservationAndReassignsToNextEligibleRider() {
        UUID orderId = insertOrder("READY", "SUCCEEDED");
        UUID riderA = seedRider("rej-a@example.com", "Rej A", true, 0, 0, 2, 17.402, 78.500, BASE_INSTANT);
        UUID riderB = seedRider("rej-b@example.com", "Rej B", true, 0, 0, 2, 17.405, 78.500, BASE_INSTANT);
        assertThat(dispatchService.dispatchOrder(orderId)).isTrue();
        UUID offerA = singleOfferIdForOrder(orderId);
        assertThat(offerRiderId(offerA)).isEqualTo(riderA);

        dispatchService.rejectOffer(riderA, offerA);

        assertThat(offerStatus(offerA)).isEqualTo("REJECTED");
        assertThat(riderReservedOffers(riderA)).isZero();

        Map<String, Object> reassigned = jdbcTemplate.queryForMap(
                "SELECT rider_id, status FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'",
                orderId);
        assertThat(reassigned.get("rider_id")).isEqualTo(riderB);
        assertThat(riderReservedOffers(riderB)).isEqualTo(1);
    }

    @Test
    void duplicateDispatchEventsAndWorkerRetriesRemainIdempotent() {
        UUID orderId = insertOrder("READY", "SUCCEEDED");
        UUID riderId = seedRider("idem@example.com", "Idem", true, 0, 0, 2, 17.402, 78.500, BASE_INSTANT);

        dispatchService.handleStreamEvent(streamRecord(orderId, "ORDER_READY_FOR_DISPATCH"));
        dispatchService.handleStreamEvent(streamRecord(orderId, "ORDER_READY_FOR_DISPATCH"));
        assertThat(dispatchService.dispatchOrder(orderId)).isFalse();

        assertThat(countOffersForOrder(orderId)).isEqualTo(1);
        assertThat(riderReservedOffers(riderId)).isEqualTo(1);
    }

    @Test
    void rollsBackOfferAcceptanceWhenAssignmentInsertFails() throws Exception {
        UUID orderId = insertOrder("READY", "SUCCEEDED");
        RiderFixture rider = seedRiderFixture("rollback@example.com", 2, 17.402, 78.500, BASE_INSTANT);
        assertThat(dispatchService.dispatchOrder(orderId)).isTrue();
        UUID offerId = singleOfferIdForOrder(orderId);

        String suffix = UUID.randomUUID().toString().replace("-", "");
        String seqName = "tmp_assign_fail_seq_" + suffix;
        String fnName = "tmp_assign_fail_fn_" + suffix;
        String triggerName = "tmp_assign_fail_trg_" + suffix;
        jdbcTemplate.execute("CREATE SEQUENCE " + seqName);
        jdbcTemplate.execute(
                "CREATE FUNCTION " + fnName + "() RETURNS trigger AS $$ "
                        + "BEGIN PERFORM nextval('" + seqName + "'); "
                        + "RAISE EXCEPTION 'simulated assignment insert failure'; "
                        + "END; $$ LANGUAGE plpgsql");
        jdbcTemplate.execute(
                "CREATE TRIGGER " + triggerName + " BEFORE INSERT ON rider_assignments "
                        + "FOR EACH ROW EXECUTE FUNCTION " + fnName + "()");
        try {
            ResponseEntity<String> response = exchange(
                    HttpMethod.POST,
                    "/api/riders/" + rider.riderId() + "/offers/" + offerId + "/accept",
                    signJwt(rider.userId(), "RIDER"));
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);

            Long calls = jdbcTemplate.queryForObject("SELECT last_value FROM " + seqName, Long.class);
            assertThat(calls).isEqualTo(1L);
            assertThat(offerStatus(offerId)).isEqualTo("PENDING");
            assertThat(countAssignmentsForOrder(orderId)).isZero();
            assertThat(riderReservedOffers(rider.riderId())).isEqualTo(1);
            assertThat(riderActiveAssignments(rider.riderId())).isZero();
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + triggerName + " ON rider_assignments");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + fnName + "()");
            jdbcTemplate.execute("DROP SEQUENCE IF EXISTS " + seqName);
        }
    }

    @Test
    void recoversReassignmentViaOutboxAfterReleaseWhenImmediateDispatchFails() {
        UUID orderId = insertOrder("READY", "SUCCEEDED");
        UUID riderA = seedRider("rec-a@example.com", "Rec A", true, 0, 0, 2, 17.402, 78.500, BASE_INSTANT);
        UUID riderB = seedRider("rec-b@example.com", "Rec B", true, 0, 0, 2, 17.405, 78.500, BASE_INSTANT);

        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(BASE_INSTANT, ZoneOffset.UTC);
        jdbcTemplate.update(
                "INSERT INTO outbox_events ("
                        + "id, aggregate_type, aggregate_id, event_type, payload, status, attempts, "
                        + "next_attempt_at, created_at, published_at, stream_record_id"
                        + ") VALUES (?, 'ORDER', ?, 'ORDER_READY_FOR_DISPATCH', "
                        + "?::jsonb, 'PUBLISHED', 1, ?, ?, ?, '1735052400000-0')",
                UUID.randomUUID(),
                orderId,
                "{\"orderId\":\"" + orderId + "\",\"restaurantId\":\"" + restaurantId + "\"}",
                nowUtc,
                nowUtc,
                nowUtc);

        assertThat(dispatchService.dispatchOrder(orderId)).isTrue();
        UUID offerA = singleOfferIdForOrder(orderId);
        assertThat(offerRiderId(offerA)).isEqualTo(riderA);

        clock.setInstant(BASE_INSTANT.plus(OFFER_TTL));
        jdbcTemplate.update(
                "UPDATE riders SET location_updated_at = ? WHERE id IN (?, ?)",
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC),
                riderA,
                riderB);

        String suffix = UUID.randomUUID().toString().replace("-", "");
        String seqName = "tmp_reassign_fail_seq_" + suffix;
        String fnName = "tmp_reassign_fail_fn_" + suffix;
        String triggerName = "tmp_reassign_fail_trg_" + suffix;
        jdbcTemplate.execute("CREATE SEQUENCE " + seqName);
        jdbcTemplate.execute(
                "CREATE FUNCTION " + fnName + "() RETURNS trigger AS $$ "
                        + "BEGIN IF nextval('" + seqName + "') = 1 THEN "
                        + "RAISE EXCEPTION 'simulated post-release reassignment failure'; "
                        + "END IF; RETURN NEW; END; $$ LANGUAGE plpgsql");
        jdbcTemplate.execute(
                "CREATE TRIGGER " + triggerName + " BEFORE INSERT ON dispatch_offers "
                        + "FOR EACH ROW EXECUTE FUNCTION " + fnName + "()");
        try {
            assertThatThrownBy(() -> dispatchService.expirePendingOffers())
                    .hasMessageContaining("simulated post-release reassignment failure");

            assertThat(offerStatus(offerA)).isEqualTo("EXPIRED");
            assertThat(riderReservedOffers(riderA)).isZero();
            assertThat(countPendingOffersForOrder(orderId)).isZero();

            Map<String, Object> requeuedOutbox = jdbcTemplate.queryForMap(
                    "SELECT status, attempts, lock_token, published_at, stream_record_id "
                            + "FROM outbox_events "
                            + "WHERE aggregate_type = 'ORDER' AND aggregate_id = ? "
                            + "AND event_type = 'ORDER_READY_FOR_DISPATCH'",
                    orderId);
            assertThat(requeuedOutbox.get("status")).isEqualTo("PENDING");
            assertThat(requeuedOutbox.get("attempts")).isEqualTo(0);
            assertThat(requeuedOutbox.get("lock_token")).isNull();
            assertThat(requeuedOutbox.get("published_at")).isNull();
            assertThat(requeuedOutbox.get("stream_record_id")).isNull();

            List<OutboxEventRecord> claimed = outboxEventRepository.claimPendingBatch(
                    "recovery-worker", 10, clock.instant(), Duration.ofSeconds(30));
            assertThat(claimed).hasSize(1);
            OutboxEventRecord event = claimed.get(0);
            StreamEventMessage message = new StreamEventMessage(
                    event.id(),
                    event.aggregateType(),
                    event.aggregateId(),
                    event.eventType(),
                    event.payloadJson(),
                    event.createdAt());
            dispatchService.handleStreamEvent(
                    new StreamEventRecord("1735052430000-0", RedisStreamConstants.DISPATCH_STREAM_KEY, message));

            Map<String, Object> recoveredOffer = jdbcTemplate.queryForMap(
                    "SELECT rider_id, status FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'",
                    orderId);
            assertThat(recoveredOffer.get("rider_id")).isEqualTo(riderB);
            assertThat(riderReservedOffers(riderB)).isEqualTo(1);
            assertThat(riderReservedOffers(riderA)).isZero();
            assertNoCapacityOverflow();
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + triggerName + " ON dispatch_offers");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + fnName + "()");
            jdbcTemplate.execute("DROP SEQUENCE IF EXISTS " + seqName);
        }
    }

    @Test
    void expiresPendingOffersInBoundedBatchesUntilBacklogIsDrained() {
        UUID order1 = insertOrder("READY", "SUCCEEDED");
        UUID order2 = insertOrder("READY", "SUCCEEDED");
        UUID order3 = insertOrder("READY", "SUCCEEDED");
        UUID rider1 = seedRider("batch-1@example.com", "Batch 1", true, 0, 1, 2, 17.402, 78.500, BASE_INSTANT);
        UUID rider2 = seedRider("batch-2@example.com", "Batch 2", true, 0, 1, 2, 17.403, 78.500, BASE_INSTANT);
        UUID rider3 = seedRider("batch-3@example.com", "Batch 3", true, 0, 1, 2, 17.404, 78.500, BASE_INSTANT);

        UUID offer1 = insertOffer(order1, rider1, "PENDING", BASE_INSTANT.minusSeconds(60), BASE_INSTANT.minusSeconds(30));
        UUID offer2 = insertOffer(order2, rider2, "PENDING", BASE_INSTANT.minusSeconds(50), BASE_INSTANT.minusSeconds(20));
        UUID offer3 = insertOffer(order3, rider3, "PENDING", BASE_INSTANT.minusSeconds(40), BASE_INSTANT.minusSeconds(10));

        jdbcTemplate.update("UPDATE riders SET available = FALSE WHERE id IN (?, ?, ?)", rider1, rider2, rider3);

        assertThat(dispatchService.expirePendingOffers(2)).isEqualTo(2);
        assertThat(offerStatus(offer1)).isEqualTo("EXPIRED");
        assertThat(offerStatus(offer2)).isEqualTo("EXPIRED");
        assertThat(offerStatus(offer3)).isEqualTo("PENDING");
        assertThat(totalReservedOffers()).isEqualTo(1);

        assertThat(dispatchService.expirePendingOffers(2)).isEqualTo(1);
        assertThat(offerStatus(offer3)).isEqualTo("EXPIRED");
        assertThat(totalReservedOffers()).isZero();

        assertThat(dispatchService.expirePendingOffers(2)).isZero();
        assertThatThrownBy(() -> dispatchService.expirePendingOffers(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void preventsDoubleAssignmentUnderConcurrentDispatchAndExpiryRace() throws Exception {
        UUID orderId = insertOrder("READY", "SUCCEEDED");
        RiderFixture riderA = seedRiderFixture("race-a@example.com", 2, 17.402, 78.500, BASE_INSTANT);
        seedRiderFixture("race-b@example.com", 2, 17.405, 78.500, BASE_INSTANT);

        CountDownLatch dispatchReady = new CountDownLatch(2);
        CountDownLatch dispatchStart = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<Boolean> first = executor.submit(() -> {
                dispatchReady.countDown();
                dispatchStart.await(10, TimeUnit.SECONDS);
                return dispatchService.dispatchOrder(orderId);
            });
            Future<Boolean> second = executor.submit(() -> {
                dispatchReady.countDown();
                dispatchStart.await(10, TimeUnit.SECONDS);
                return dispatchService.dispatchOrder(orderId);
            });
            assertThat(dispatchReady.await(10, TimeUnit.SECONDS)).isTrue();
            dispatchStart.countDown();
            boolean firstResult = first.get(30, TimeUnit.SECONDS);
            boolean secondResult = second.get(30, TimeUnit.SECONDS);
            assertThat(firstResult ^ secondResult).isTrue();
        }

        assertThat(countPendingOffersForOrder(orderId)).isEqualTo(1);
        assertThat(totalReservedOffers()).isEqualTo(1);

        UUID offerId = singleOfferIdForOrder(orderId);
        assertThat(offerRiderId(offerId)).isEqualTo(riderA.riderId());
        clock.setInstant(BASE_INSTANT.plus(OFFER_TTL));
        jdbcTemplate.update(
                "UPDATE riders SET location_updated_at = ?",
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        String tokenA = signJwt(riderA.userId(), "RIDER");
        CountDownLatch acceptReady = new CountDownLatch(2);
        CountDownLatch acceptStart = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<ResponseEntity<String>> acceptCall = executor.submit(() -> {
                acceptReady.countDown();
                acceptStart.await(10, TimeUnit.SECONDS);
                return exchange(
                        HttpMethod.POST,
                        "/api/riders/" + riderA.riderId() + "/offers/" + offerId + "/accept",
                        tokenA);
            });
            Future<Integer> expireCall = executor.submit(() -> {
                acceptReady.countDown();
                acceptStart.await(10, TimeUnit.SECONDS);
                return dispatchService.expirePendingOffers();
            });
            assertThat(acceptReady.await(10, TimeUnit.SECONDS)).isTrue();
            acceptStart.countDown();
            ResponseEntity<String> acceptResponse = acceptCall.get(30, TimeUnit.SECONDS);
            expireCall.get(30, TimeUnit.SECONDS);
            assertThat(acceptResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        }

        assertThat(countAssignmentsForOrder(orderId)).isZero();
        assertNoCapacityOverflow();
    }

    @Test
    void preventsCapacityOverflowUnderConcurrentDispatchAndAcceptance() throws Exception {
        RiderFixture rider = seedRiderFixture("cap@example.com", 2, 17.402, 78.500, BASE_INSTANT);
        List<UUID> orderIds = List.of(
                insertOrder("READY", "SUCCEEDED"),
                insertOrder("READY", "SUCCEEDED"),
                insertOrder("READY", "SUCCEEDED"));

        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch start = new CountDownLatch(1);
        int dispatchedCount = 0;
        try (ExecutorService executor = Executors.newFixedThreadPool(3)) {
            List<Future<Boolean>> futures = orderIds.stream()
                    .map(orderId -> executor.submit(() -> {
                        ready.countDown();
                        start.await(10, TimeUnit.SECONDS);
                        return dispatchService.dispatchOrder(orderId);
                    }))
                    .toList();
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Boolean> future : futures) {
                if (future.get(30, TimeUnit.SECONDS)) {
                    dispatchedCount++;
                }
            }
        }

        assertThat(dispatchedCount).isEqualTo(2);
        assertThat(riderReservedOffers(rider.riderId())).isEqualTo(2);
        assertThat(riderActiveAssignments(rider.riderId())).isZero();
        assertNoCapacityOverflow();

        List<UUID> offerIds = jdbcTemplate.queryForList(
                "SELECT id FROM dispatch_offers WHERE rider_id = ? AND status = 'PENDING'",
                UUID.class,
                rider.riderId());
        String token = signJwt(rider.userId(), "RIDER");
        CountDownLatch acceptReady = new CountDownLatch(offerIds.size());
        CountDownLatch acceptStart = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(offerIds.size())) {
            List<Future<ResponseEntity<String>>> futures = offerIds.stream()
                    .map(offerId -> executor.submit(() -> {
                        acceptReady.countDown();
                        acceptStart.await(10, TimeUnit.SECONDS);
                        return exchange(
                                HttpMethod.POST,
                                "/api/riders/" + rider.riderId() + "/offers/" + offerId + "/accept",
                                token);
                    }))
                    .toList();
            assertThat(acceptReady.await(10, TimeUnit.SECONDS)).isTrue();
            acceptStart.countDown();
            for (Future<ResponseEntity<String>> future : futures) {
                assertThat(future.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            }
        }

        assertThat(riderReservedOffers(rider.riderId())).isZero();
        assertThat(riderActiveAssignments(rider.riderId())).isEqualTo(2);
        assertNoCapacityOverflow();
    }

    private StreamEventRecord streamRecord(UUID orderId, String eventType) {
        StreamEventMessage message = new StreamEventMessage(
                UUID.randomUUID(),
                "ORDER",
                orderId,
                eventType,
                "{\"orderId\":\"" + orderId + "\",\"restaurantId\":\"" + restaurantId + "\"}",
                BASE_INSTANT);
        return new StreamEventRecord("1735052400000-0", RedisStreamConstants.DISPATCH_STREAM_KEY, message);
    }

    private UUID insertOrder(String status, String paymentStatus) {
        UUID orderId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(BASE_INSTANT, ZoneOffset.UTC);
        jdbcTemplate.update(
                "INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total_amount, "
                        + "delivery_latitude, delivery_longitude, idempotency_key, request_fingerprint, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, 250.00, 17.42, 78.52, ?, ?, ?, ?)",
                orderId,
                customerId,
                restaurantId,
                status,
                paymentStatus,
                "idem-" + orderId,
                "fp-" + orderId,
                now,
                now);
        return orderId;
    }

    private UUID insertOffer(UUID orderId, UUID riderId, String status, Instant createdAt, Instant expiresAt) {
        UUID offerId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO dispatch_offers (id, order_id, rider_id, status, distance_meters, created_at, expires_at) "
                        + "VALUES (?, ?, ?, ?, 250.00, ?, ?)",
                offerId,
                orderId,
                riderId,
                status,
                OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC),
                OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC));
        return offerId;
    }

    private RiderFixture seedRiderFixture(
            String email, int capacity, double lat, double lng, Instant locationUpdatedAt) {
        UUID userId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        insertUser(userId, email, "RIDER");
        jdbcTemplate.update(
                "INSERT INTO riders (id, user_id, name, capacity, active_assignments, reserved_offers, available, "
                        + "last_latitude, last_longitude, location_updated_at) "
                        + "VALUES (?, ?, ?, ?, 0, 0, TRUE, ?, ?, ?)",
                riderId,
                userId,
                email,
                capacity,
                lat,
                lng,
                OffsetDateTime.ofInstant(locationUpdatedAt, ZoneOffset.UTC));
        return new RiderFixture(userId, riderId);
    }

    private UUID seedRider(
            String email,
            String name,
            boolean available,
            int activeAssignments,
            int reservedOffers,
            int capacity,
            double lat,
            double lng,
            Instant locationUpdatedAt) {
        UUID userId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        insertUser(userId, email, "RIDER");
        jdbcTemplate.update(
                "INSERT INTO riders (id, user_id, name, capacity, active_assignments, reserved_offers, available, "
                        + "last_latitude, last_longitude, location_updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                riderId,
                userId,
                name,
                capacity,
                activeAssignments,
                reservedOffers,
                available,
                lat,
                lng,
                OffsetDateTime.ofInstant(locationUpdatedAt, ZoneOffset.UTC));
        return riderId;
    }

    private void insertUser(UUID id, String email, String role) {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, ?)",
                id,
                email,
                "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu",
                role);
    }

    private int countOffersForOrder(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ?", Integer.class, orderId);
    }

    private int countPendingOffersForOrder(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'",
                Integer.class,
                orderId);
    }

    private int countAssignmentsForOrder(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_assignments WHERE order_id = ? AND status = 'ACTIVE'",
                Integer.class,
                orderId);
    }

    private UUID singleOfferIdForOrder(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM dispatch_offers WHERE order_id = ?", UUID.class, orderId);
    }

    private UUID offerRiderId(UUID offerId) {
        return jdbcTemplate.queryForObject(
                "SELECT rider_id FROM dispatch_offers WHERE id = ?", UUID.class, offerId);
    }

    private String offerStatus(UUID offerId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM dispatch_offers WHERE id = ?", String.class, offerId);
    }

    private int riderReservedOffers(UUID riderId) {
        return jdbcTemplate.queryForObject(
                "SELECT reserved_offers FROM riders WHERE id = ?", Integer.class, riderId);
    }

    private int riderActiveAssignments(UUID riderId) {
        return jdbcTemplate.queryForObject(
                "SELECT active_assignments FROM riders WHERE id = ?", Integer.class, riderId);
    }

    private int totalReservedOffers() {
        return jdbcTemplate.queryForObject("SELECT COALESCE(SUM(reserved_offers), 0) FROM riders", Integer.class);
    }

    private void assertNoCapacityOverflow() {
        Integer overflows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM riders WHERE active_assignments + reserved_offers > capacity "
                        + "OR active_assignments < 0 OR reserved_offers < 0",
                Integer.class);
        assertThat(overflows).isZero();
    }

    private ResponseEntity<String> exchange(HttpMethod method, String path, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        if (bearerToken != null) {
            headers.setBearerAuth(bearerToken);
        }
        return restTemplate.exchange(path, method, new HttpEntity<>(headers), String.class);
    }

    private void assertError(ResponseEntity<String> response, HttpStatus expectedStatus, String expectedCode)
            throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(expectedStatus);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("status").asInt()).isEqualTo(expectedStatus.value());
        assertThat(json.get("code").asText()).isEqualTo(expectedCode);
    }

    private String signJwt(UUID userId, String role) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(userId.toString())
                .claim("role", role)
                .issueTime(Date.from(clock.instant()))
                .expirationTime(Date.from(clock.instant().plusSeconds(3600)))
                .build();
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(),
                claims);
        jwt.sign(new MACSigner(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return value;
    }

    private record RiderFixture(UUID userId, UUID riderId) {
    }
}
