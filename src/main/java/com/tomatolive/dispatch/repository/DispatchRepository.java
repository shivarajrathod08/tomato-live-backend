package com.tomatolive.dispatch.repository;

import com.tomatolive.dispatch.dto.DispatchOffersResponse.DispatchOfferItem;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class DispatchRepository {

    private static final String HAVERSINE_METERS_SQL = haversineMetersSql("?", "?");

    private final JdbcTemplate jdbcTemplate;

    public DispatchRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<OrderDispatchSnapshot> lockOrderForDispatch(UUID orderId) {
        List<OrderDispatchSnapshot> rows = jdbcTemplate.query(
                "SELECT o.id, o.status, o.payment_status, r.latitude, r.longitude "
                        + "FROM orders o "
                        + "JOIN restaurants r ON r.id = o.restaurant_id "
                        + "WHERE o.id = ? "
                        + "FOR UPDATE OF o",
                (rs, rowNum) -> new OrderDispatchSnapshot(
                        rs.getObject("id", UUID.class),
                        rs.getString("status"),
                        rs.getString("payment_status"),
                        rs.getDouble("latitude"),
                        rs.getDouble("longitude")),
                orderId);
        return rows.stream().findFirst();
    }

    public void lockOrderRow(UUID orderId) {
        jdbcTemplate.query(
                "SELECT id FROM orders WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                orderId);
    }

    public boolean hasActiveAssignmentOrPendingOffer(UUID orderId) {
        Boolean exists = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM rider_assignments WHERE order_id = ? AND status = 'ACTIVE') "
                        + "OR EXISTS (SELECT 1 FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING')",
                Boolean.class,
                orderId,
                orderId);
        return Boolean.TRUE.equals(exists);
    }

    public Optional<EligibleRider> lockNearestEligibleRider(
            UUID orderId,
            double restaurantLat,
            double restaurantLng,
            double maxRadiusMeters,
            OffsetDateTime onlineSince,
            OffsetDateTime now) {
        List<EligibleRider> rows = jdbcTemplate.query(
                "SELECT r.id, " + HAVERSINE_METERS_SQL + " AS distance_meters "
                        + "FROM riders r "
                        + "WHERE r.available = TRUE "
                        + "AND r.location_updated_at IS NOT NULL "
                        + "AND r.location_updated_at >= ? "
                        + "AND r.location_updated_at <= ? "
                        + "AND r.active_assignments + r.reserved_offers < r.capacity "
                        + "AND NOT EXISTS ("
                        + "SELECT 1 FROM dispatch_offers o "
                        + "WHERE o.order_id = ? AND o.rider_id = r.id"
                        + ") "
                        + "AND " + HAVERSINE_METERS_SQL + " <= ? "
                        + "ORDER BY distance_meters ASC, r.id ASC "
                        + "LIMIT 1 "
                        + "FOR UPDATE OF r",
                (rs, rowNum) -> new EligibleRider(
                        rs.getObject("id", UUID.class),
                        rs.getDouble("distance_meters")),
                restaurantLat,
                restaurantLat,
                restaurantLng,
                onlineSince,
                now,
                orderId,
                restaurantLat,
                restaurantLat,
                restaurantLng,
                maxRadiusMeters);
        return rows.stream().findFirst();
    }

    public void lockRiderRow(UUID riderId) {
        jdbcTemplate.query(
                "SELECT id FROM riders WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                riderId);
    }

    public boolean incrementReservedOffers(UUID riderId) {
        int updated = jdbcTemplate.update(
                "UPDATE riders "
                        + "SET reserved_offers = reserved_offers + 1 "
                        + "WHERE id = ? AND active_assignments + reserved_offers < capacity",
                riderId);
        return updated == 1;
    }

    public boolean decrementReservedOffers(UUID riderId) {
        int updated = jdbcTemplate.update(
                "UPDATE riders "
                        + "SET reserved_offers = reserved_offers - 1 "
                        + "WHERE id = ? AND reserved_offers > 0",
                riderId);
        return updated == 1;
    }

    public boolean promoteReservationToAssignment(UUID riderId) {
        int updated = jdbcTemplate.update(
                "UPDATE riders "
                        + "SET reserved_offers = reserved_offers - 1, "
                        + "active_assignments = active_assignments + 1 "
                        + "WHERE id = ? AND reserved_offers > 0 AND active_assignments < capacity",
                riderId);
        return updated == 1;
    }

    public void insertPendingOffer(
            UUID offerId,
            UUID orderId,
            UUID riderId,
            BigDecimal distanceMeters,
            OffsetDateTime createdAt,
            OffsetDateTime expiresAt) {
        jdbcTemplate.update(
                "INSERT INTO dispatch_offers "
                        + "(id, order_id, rider_id, status, distance_meters, created_at, expires_at) "
                        + "VALUES (?, ?, ?, 'PENDING', ?, ?, ?)",
                offerId,
                orderId,
                riderId,
                distanceMeters,
                createdAt,
                expiresAt);
    }

    public List<DispatchOfferItem> findUnexpiredPendingOffersByRiderId(UUID riderId, OffsetDateTime now) {
        return jdbcTemplate.query(
                "SELECT id, order_id "
                        + "FROM dispatch_offers "
                        + "WHERE rider_id = ? AND status = 'PENDING' AND expires_at > ? "
                        + "ORDER BY created_at ASC, id ASC",
                (rs, rowNum) -> new DispatchOfferItem(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class)),
                riderId,
                now);
    }

    public Optional<UUID> findOrderIdByOfferId(UUID offerId) {
        List<UUID> rows = jdbcTemplate.query(
                "SELECT order_id FROM dispatch_offers WHERE id = ?",
                (rs, rowNum) -> rs.getObject("order_id", UUID.class),
                offerId);
        return rows.stream().findFirst();
    }

    public Optional<OfferSnapshot> lockOfferById(UUID offerId) {
        List<OfferSnapshot> rows = jdbcTemplate.query(
                "SELECT id, order_id, rider_id, status, expires_at "
                        + "FROM dispatch_offers "
                        + "WHERE id = ? "
                        + "FOR UPDATE",
                (rs, rowNum) -> new OfferSnapshot(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        rs.getString("status"),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant()),
                offerId);
        return rows.stream().findFirst();
    }

    public boolean markOfferAccepted(UUID offerId, UUID riderId, OffsetDateTime now) {
        int updated = jdbcTemplate.update(
                "UPDATE dispatch_offers "
                        + "SET status = 'ACCEPTED', responded_at = ? "
                        + "WHERE id = ? AND rider_id = ? AND status = 'PENDING' AND expires_at > ?",
                now,
                offerId,
                riderId,
                now);
        return updated == 1;
    }

    public boolean markOfferReleased(UUID offerId, UUID riderId, String status, OffsetDateTime now) {
        int updated = jdbcTemplate.update(
                "UPDATE dispatch_offers "
                        + "SET status = ?, responded_at = ? "
                        + "WHERE id = ? AND rider_id = ? AND status = 'PENDING'",
                status,
                now,
                offerId,
                riderId);
        return updated == 1;
    }

    public boolean markExpiredOffer(UUID offerId, UUID riderId, OffsetDateTime now) {
        int updated = jdbcTemplate.update(
                "UPDATE dispatch_offers "
                        + "SET status = 'EXPIRED', responded_at = ? "
                        + "WHERE id = ? AND rider_id = ? AND status = 'PENDING' AND expires_at <= ?",
                now,
                offerId,
                riderId,
                now);
        return updated == 1;
    }

    public void requeueDispatchOutbox(UUID orderId, OffsetDateTime now) {
        jdbcTemplate.update(
                "INSERT INTO outbox_events ("
                        + "id, aggregate_type, aggregate_id, event_type, payload, status, attempts, "
                        + "next_attempt_at, created_at"
                        + ") "
                        + "SELECT ?, 'ORDER', o.id, 'ORDER_READY_FOR_DISPATCH', "
                        + "jsonb_build_object('orderId', o.id::text, 'restaurantId', o.restaurant_id::text), "
                        + "'PENDING', 0, ?, ? "
                        + "FROM orders o "
                        + "WHERE o.id = ? AND o.status = 'READY' AND o.payment_status = 'SUCCEEDED' "
                        + "ON CONFLICT (aggregate_type, aggregate_id, event_type) DO UPDATE "
                        + "SET status = 'PENDING', "
                        + "attempts = 0, "
                        + "next_attempt_at = EXCLUDED.next_attempt_at, "
                        + "locked_at = NULL, "
                        + "locked_by = NULL, "
                        + "lock_token = NULL, "
                        + "published_at = NULL, "
                        + "stream_record_id = NULL, "
                        + "last_error = NULL",
                UUID.randomUUID(),
                now,
                now,
                orderId);
    }

    public List<ExpiredOfferCandidate> findExpiredPendingOffers(OffsetDateTime now, int limit) {
        return jdbcTemplate.query(
                "SELECT id, order_id, rider_id "
                        + "FROM dispatch_offers "
                        + "WHERE status = 'PENDING' AND expires_at <= ? "
                        + "ORDER BY expires_at ASC, id ASC "
                        + "LIMIT ?",
                (rs, rowNum) -> new ExpiredOfferCandidate(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class)),
                now,
                limit);
    }

    public void insertActiveAssignment(
            UUID assignmentId,
            UUID orderId,
            UUID riderId,
            UUID offerId,
            OffsetDateTime assignedAt) {
        jdbcTemplate.update(
                "INSERT INTO rider_assignments (id, order_id, rider_id, offer_id, status, assigned_at) "
                        + "VALUES (?, ?, ?, ?, 'ACTIVE', ?)",
                assignmentId,
                orderId,
                riderId,
                offerId,
                assignedAt);
    }

    public List<UUID> findRecoverableReadyOrderIds(
            double maxRadiusMeters,
            OffsetDateTime onlineSince,
            OffsetDateTime now,
            int limit) {
        return jdbcTemplate.query(
                "SELECT o.id "
                        + "FROM orders o "
                        + "JOIN restaurants rest ON rest.id = o.restaurant_id "
                        + "WHERE o.status = 'READY' "
                        + "AND o.payment_status = 'SUCCEEDED' "
                        + "AND NOT EXISTS ("
                        + "SELECT 1 FROM rider_assignments a "
                        + "WHERE a.order_id = o.id AND a.status = 'ACTIVE'"
                        + ") "
                        + "AND NOT EXISTS ("
                        + "SELECT 1 FROM dispatch_offers d "
                        + "WHERE d.order_id = o.id AND d.status = 'PENDING'"
                        + ") "
                        + "AND EXISTS ("
                        + "SELECT 1 FROM riders r "
                        + "WHERE r.available = TRUE "
                        + "AND r.location_updated_at IS NOT NULL "
                        + "AND r.location_updated_at >= ? "
                        + "AND r.location_updated_at <= ? "
                        + "AND r.active_assignments + r.reserved_offers < r.capacity "
                        + "AND NOT EXISTS ("
                        + "SELECT 1 FROM dispatch_offers prev "
                        + "WHERE prev.order_id = o.id AND prev.rider_id = r.id"
                        + ") "
                        + "AND " + haversineMetersSql("rest.latitude", "rest.longitude") + " <= ?"
                        + ") "
                        + "ORDER BY o.updated_at ASC, o.id ASC "
                        + "LIMIT ?",
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                onlineSince,
                now,
                maxRadiusMeters,
                limit);
    }

    public static OffsetDateTime toUtc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static String haversineMetersSql(String latExpr, String lngExpr) {
        return "6371000.0 * 2.0 * asin(sqrt(least(1.0, greatest(0.0, "
                + "power(sin(radians(r.last_latitude - " + latExpr + ") / 2.0), 2) "
                + "+ cos(radians(" + latExpr + ")) * cos(radians(r.last_latitude)) "
                + "* power(sin(radians(r.last_longitude - " + lngExpr + ") / 2.0), 2)"
                + "))))";
    }

    public record OrderDispatchSnapshot(
            UUID id,
            String status,
            String paymentStatus,
            double restaurantLatitude,
            double restaurantLongitude) {
    }

    public record EligibleRider(UUID riderId, double distanceMeters) {
    }

    public record OfferSnapshot(
            UUID id,
            UUID orderId,
            UUID riderId,
            String status,
            Instant expiresAt) {
    }

    public record ExpiredOfferCandidate(UUID offerId, UUID orderId, UUID riderId) {
    }
}
