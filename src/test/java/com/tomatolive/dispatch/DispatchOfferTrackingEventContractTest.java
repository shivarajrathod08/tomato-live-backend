package com.tomatolive.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.tomatolive.dispatch.repository.DispatchRepository;
import com.tomatolive.dispatch.repository.DispatchRepository.OfferSnapshot;
import com.tomatolive.order.dto.OrderTrackingEvent;
import com.tomatolive.order.repository.OrderRepository;
import com.tomatolive.order.repository.OrderRepository.OrderTrackingSnapshot;
import com.tomatolive.order.service.OrderTrackingBroadcaster;
import com.tomatolive.rider.repository.RiderRepository;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=" + DispatchOfferTrackingEventContractTest.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "tomato.dispatch.max-radius-meters=5000",
                "tomato.database.url=jdbc:postgresql://localhost:5432/tomatolive",
                "tomato.database.username=test-db-user",
                "tomato.database.password=test-only-db-password",
                "management.health.db.enabled=false",
                "management.health.redis.enabled=false",
                "spring.flyway.enabled=false"
        })
@Import({
        DispatchOfferTrackingEventContractTest.FixedClockConfiguration.class,
        DispatchOfferTrackingEventContractTest.RecordingTransactionConfiguration.class
})
class DispatchOfferTrackingEventContractTest {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-25T05:30:00Z");

    @TestConfiguration
    static class FixedClockConfiguration {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }
    }

    @TestConfiguration
    static class RecordingTransactionConfiguration {

        @Bean
        @Primary
        RecordingTransactionManager recordingTransactionManager() {
            return new RecordingTransactionManager();
        }
    }

    static final class RecordingTransactionManager extends AbstractPlatformTransactionManager {

        private final AtomicBoolean committed = new AtomicBoolean();
        private final AtomicBoolean rolledBack = new AtomicBoolean();

        void reset() {
            committed.set(false);
            rolledBack.set(false);
        }

        boolean isCommitted() {
            return committed.get();
        }

        boolean isRolledBack() {
            return rolledBack.get();
        }

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            committed.set(true);
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            rolledBack.set(true);
        }
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RecordingTransactionManager transactionManager;

    @MockitoBean
    private DispatchRepository dispatchRepository;

    @MockitoBean
    private RiderRepository riderRepository;

    @MockitoBean
    private OrderRepository orderRepository;

    @MockitoSpyBean
    private OrderTrackingBroadcaster orderTrackingBroadcaster;

    private UUID riderUserId;
    private UUID riderId;
    private UUID otherRiderId;
    private UUID orderId;
    private UUID offerId;

    @BeforeEach
    void setUp() {
        transactionManager.reset();
        riderUserId = UUID.randomUUID();
        riderId = UUID.randomUUID();
        otherRiderId = UUID.randomUUID();
        orderId = UUID.randomUUID();
        offerId = UUID.randomUUID();

        when(riderRepository.findIdByUserId(riderUserId)).thenReturn(Optional.of(riderId));
        when(riderRepository.existsById(riderId)).thenReturn(true);
        when(riderRepository.existsById(otherRiderId)).thenReturn(true);
        when(dispatchRepository.findOrderIdByOfferId(offerId)).thenReturn(Optional.of(orderId));
        when(dispatchRepository.lockOfferById(offerId)).thenReturn(Optional.of(
                new OfferSnapshot(offerId, orderId, riderId, "PENDING", FIXED_NOW.plusSeconds(30))));
        when(dispatchRepository.markOfferAccepted(eq(offerId), eq(riderId), any(OffsetDateTime.class)))
                .thenReturn(true);
        when(dispatchRepository.promoteReservationToAssignment(riderId)).thenReturn(true);
    }

    @AfterEach
    void resetBroadcaster() {
        clearInvocations(orderTrackingBroadcaster);
    }

    @Test
    void publishesTrackingEventAfterCommitWhenOfferAccepted() throws Exception {
        OrderTrackingSnapshot initialSnapshot = new OrderTrackingSnapshot(
                orderId, "READY", null, null, null, null, 17.39, 78.49, 17.42, 78.52);
        OrderTrackingSnapshot assignedSnapshot = new OrderTrackingSnapshot(
                orderId, "READY", riderId, 17.392, 78.492, FIXED_NOW, 17.39, 78.49, 17.42, 78.52);
        AtomicBoolean publishedBeforeCommit = new AtomicBoolean();
        AtomicReference<OrderTrackingSnapshot> snapshotRef = new AtomicReference<>(initialSnapshot);

        when(orderRepository.findTrackingSnapshot(orderId)).thenAnswer(invocation -> {
            if (!transactionManager.isCommitted() && snapshotRef.get() == assignedSnapshot) {
                publishedBeforeCommit.set(true);
            }
            return Optional.of(snapshotRef.get());
        });

        orderTrackingBroadcaster.subscribe(orderId);
        clearInvocations(orderTrackingBroadcaster);
        snapshotRef.set(assignedSnapshot);

        ResponseEntity<String> response = postAccept(riderId, offerId, signJwt(riderUserId, "RIDER"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("offer_id").asText()).isEqualTo(offerId.toString());
        assertThat(json.get("order_id").asText()).isEqualTo(orderId.toString());
        assertThat(json.get("rider_id").asText()).isEqualTo(riderId.toString());
        assertThat(json.get("status").asText()).isEqualTo("ACCEPTED");

        verify(orderTrackingBroadcaster).publishAfterCommit(orderId);
        verify(orderTrackingBroadcaster).publishLatest(orderId);
        assertThat(transactionManager.isCommitted()).isTrue();
        assertThat(publishedBeforeCommit.get()).isFalse();
    }

    @Test
    void doesNotPublishTrackingEventWhenOfferAcceptanceRollsBack() {
        OrderTrackingSnapshot initialSnapshot = new OrderTrackingSnapshot(
                orderId, "READY", null, null, null, null, 17.39, 78.49, 17.42, 78.52);
        when(orderRepository.findTrackingSnapshot(orderId)).thenReturn(Optional.of(initialSnapshot));
        when(dispatchRepository.promoteReservationToAssignment(riderId)).thenReturn(false);

        orderTrackingBroadcaster.subscribe(orderId);
        clearInvocations(orderTrackingBroadcaster);

        ResponseEntity<String> response = postAccept(riderId, offerId, signJwt(riderUserId, "RIDER"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(transactionManager.isRolledBack()).isTrue();
        assertThat(transactionManager.isCommitted()).isFalse();
        verify(orderTrackingBroadcaster, never()).publishLatest(any());
    }

    @Test
    void doesNotPublishTrackingEventWhenOfferAcceptanceFails() {
        String token = signJwt(riderUserId, "RIDER");

        when(dispatchRepository.lockOfferById(offerId)).thenReturn(Optional.of(
                new OfferSnapshot(offerId, orderId, otherRiderId, "PENDING", FIXED_NOW.plusSeconds(30))));
        assertThat(postAccept(riderId, offerId, token).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        when(dispatchRepository.lockOfferById(offerId)).thenReturn(Optional.of(
                new OfferSnapshot(offerId, orderId, riderId, "PENDING", FIXED_NOW.minusSeconds(1))));
        assertThat(postAccept(riderId, offerId, token).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        when(dispatchRepository.lockOfferById(offerId)).thenReturn(Optional.of(
                new OfferSnapshot(offerId, orderId, riderId, "EXPIRED", FIXED_NOW.minusSeconds(1))));
        assertThat(postAccept(riderId, offerId, token).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        verify(orderTrackingBroadcaster, never()).publishAfterCommit(any());
        verify(orderTrackingBroadcaster, never()).publishLatest(any());
    }

    @Test
    void doesNotPublishDuplicateTrackingEventOnRepeatedAcceptance() {
        OrderTrackingSnapshot initialSnapshot = new OrderTrackingSnapshot(
                orderId, "READY", null, null, null, null, 17.39, 78.49, 17.42, 78.52);
        OrderTrackingSnapshot assignedSnapshot = new OrderTrackingSnapshot(
                orderId, "READY", riderId, 17.392, 78.492, FIXED_NOW, 17.39, 78.49, 17.42, 78.52);
        AtomicReference<String> offerStatus = new AtomicReference<>("PENDING");
        when(orderRepository.findTrackingSnapshot(orderId))
                .thenReturn(Optional.of(initialSnapshot))
                .thenReturn(Optional.of(assignedSnapshot));
        when(dispatchRepository.lockOfferById(offerId)).thenAnswer(invocation -> Optional.of(
                new OfferSnapshot(offerId, orderId, riderId, offerStatus.get(), FIXED_NOW.plusSeconds(30))));
        when(dispatchRepository.markOfferAccepted(eq(offerId), eq(riderId), any(OffsetDateTime.class)))
                .thenAnswer(invocation -> {
                    offerStatus.set("ACCEPTED");
                    return true;
                });

        orderTrackingBroadcaster.subscribe(orderId);
        clearInvocations(orderTrackingBroadcaster);
        String token = signJwt(riderUserId, "RIDER");

        assertThat(postAccept(riderId, offerId, token).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(postAccept(riderId, offerId, token).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        verify(orderTrackingBroadcaster, times(1)).publishAfterCommit(orderId);
        verify(orderTrackingBroadcaster, times(1)).publishLatest(orderId);
    }

    @Test
    void preservesExistingSseInitialSnapshotAndEventPayloadContract() throws Exception {
        OrderTrackingEvent unassigned = new OrderTrackingEvent(orderId, "PLACED", null, null, null, null, null, false);
        JsonNode unassignedJson = objectMapper.readTree(objectMapper.writeValueAsString(unassigned));
        assertThat(unassignedJson.get("order_id").asText()).isEqualTo(orderId.toString());
        assertThat(unassignedJson.get("status").asText()).isEqualTo("PLACED");
        assertThat(unassignedJson.get("rider_id").isNull()).isTrue();
        assertThat(unassignedJson.get("rider_lat").isNull()).isTrue();
        assertThat(unassignedJson.get("rider_lng").isNull()).isTrue();
        assertThat(unassignedJson.get("location_updated_at").isNull()).isTrue();
        assertThat(unassignedJson.get("eta_minutes").isNull()).isTrue();
        assertThat(unassignedJson.get("eta_available").asBoolean()).isFalse();

        OrderTrackingEvent assigned = new OrderTrackingEvent(
                orderId, "READY", riderId, 17.392, 78.492, FIXED_NOW, 11, true);
        JsonNode assignedJson = objectMapper.readTree(objectMapper.writeValueAsString(assigned));
        assertThat(assignedJson.get("order_id").asText()).isEqualTo(orderId.toString());
        assertThat(assignedJson.get("status").asText()).isEqualTo("READY");
        assertThat(assignedJson.get("rider_id").asText()).isEqualTo(riderId.toString());
        assertThat(assignedJson.get("rider_lat").asDouble()).isEqualTo(17.392);
        assertThat(assignedJson.get("rider_lng").asDouble()).isEqualTo(78.492);
        assertThat(Instant.parse(assignedJson.get("location_updated_at").asText())).isEqualTo(FIXED_NOW);
        assertThat(assignedJson.get("eta_minutes").asInt()).isEqualTo(11);
        assertThat(assignedJson.get("eta_available").asBoolean()).isTrue();
    }

    private ResponseEntity<String> postAccept(UUID targetRiderId, UUID targetOfferId, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(java.util.List.of(MediaType.APPLICATION_JSON));
        headers.setBearerAuth(token);
        return restTemplate.exchange(
                "/api/riders/" + targetRiderId + "/offers/" + targetOfferId + "/accept",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                String.class);
    }

    private String signJwt(UUID userId, String role) {
        try {
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .subject(userId.toString())
                    .claim("role", role)
                    .issueTime(Date.from(FIXED_NOW))
                    .expirationTime(Date.from(FIXED_NOW.plusSeconds(3600)))
                    .build();
            SignedJWT jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(),
                    claims);
            jwt.sign(new MACSigner(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
            return jwt.serialize();
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to sign test JWT.", exception);
        }
    }
}
