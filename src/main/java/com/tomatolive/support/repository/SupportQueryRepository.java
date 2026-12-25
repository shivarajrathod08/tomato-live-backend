package com.tomatolive.support.repository;

import com.tomatolive.support.repository.SupportFacts.DispatchSupportFacts;
import com.tomatolive.support.repository.SupportFacts.OrderSupportFacts;
import com.tomatolive.support.repository.SupportFacts.RiderSupportFacts;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SupportQueryRepository {

    private final JdbcTemplate jdbcTemplate;

    public SupportQueryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<OrderSupportFacts> findOrderSupportFacts(UUID orderId) {
        List<OrderSupportFacts> rows = jdbcTemplate.query(
                "SELECT o.id, o.customer_id, o.status, o.payment_status, o.created_at, "
                        + "(SELECT MAX(h.occurred_at) FROM order_status_history h WHERE h.order_id = o.id) "
                        + "AS last_status_changed_at, "
                        + "rest.latitude AS restaurant_latitude, rest.longitude AS restaurant_longitude, "
                        + "o.delivery_latitude, o.delivery_longitude "
                        + "FROM orders o "
                        + "JOIN restaurants rest ON rest.id = o.restaurant_id "
                        + "WHERE o.id = ?",
                (rs, rowNum) -> new OrderSupportFacts(
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getString("status"),
                        rs.getString("payment_status"),
                        toInstant(rs.getObject("created_at", OffsetDateTime.class)),
                        toInstant(rs.getObject("last_status_changed_at", OffsetDateTime.class)),
                        rs.getObject("restaurant_latitude", Double.class),
                        rs.getObject("restaurant_longitude", Double.class),
                        rs.getObject("delivery_latitude", Double.class),
                        rs.getObject("delivery_longitude", Double.class)),
                orderId);
        return rows.stream().findFirst();
    }

    public RiderSupportFacts findRiderSupportFacts(UUID orderId) {
        List<RiderSupportFacts> rows = jdbcTemplate.query(
                "SELECT ra.rider_id, ra.status AS assignment_status, ra.assigned_at, "
                        + "r.last_latitude, r.last_longitude, r.location_updated_at "
                        + "FROM rider_assignments ra "
                        + "JOIN riders r ON r.id = ra.rider_id "
                        + "WHERE ra.order_id = ? AND ra.status IN ('ACTIVE', 'COMPLETED') "
                        + "ORDER BY CASE WHEN ra.status = 'ACTIVE' THEN 0 ELSE 1 END, ra.assigned_at DESC "
                        + "LIMIT 1",
                (rs, rowNum) -> new RiderSupportFacts(
                        true,
                        rs.getObject("rider_id", UUID.class),
                        rs.getString("assignment_status"),
                        toInstant(rs.getObject("assigned_at", OffsetDateTime.class)),
                        rs.getObject("last_latitude", Double.class),
                        rs.getObject("last_longitude", Double.class),
                        toInstant(rs.getObject("location_updated_at", OffsetDateTime.class))),
                orderId);
        return rows.isEmpty() ? RiderSupportFacts.unassigned() : rows.getFirst();
    }

    public DispatchSupportFacts findDispatchSupportFacts(UUID orderId) {
        List<DispatchSupportFacts> rows = jdbcTemplate.query(
                "WITH stats AS ("
                        + "SELECT COUNT(*) AS total_offers, "
                        + "COUNT(*) FILTER (WHERE status = 'PENDING') AS pending_offers, "
                        + "COUNT(*) FILTER (WHERE status = 'ACCEPTED') AS accepted_offers, "
                        + "COUNT(*) FILTER (WHERE status = 'REJECTED') AS rejected_offers, "
                        + "COUNT(*) FILTER (WHERE status = 'EXPIRED') AS expired_offers "
                        + "FROM dispatch_offers WHERE order_id = ?"
                        + "), latest AS ("
                        + "SELECT status, created_at, expires_at, responded_at "
                        + "FROM dispatch_offers WHERE order_id = ? "
                        + "ORDER BY created_at DESC, id DESC LIMIT 1"
                        + ") "
                        + "SELECT stats.total_offers, stats.pending_offers, stats.accepted_offers, "
                        + "stats.rejected_offers, stats.expired_offers, "
                        + "latest.status AS latest_status, latest.created_at AS latest_created_at, "
                        + "latest.expires_at AS latest_expires_at, latest.responded_at AS latest_responded_at "
                        + "FROM stats LEFT JOIN latest ON TRUE",
                (rs, rowNum) -> new DispatchSupportFacts(
                        rs.getInt("total_offers"),
                        rs.getInt("pending_offers"),
                        rs.getInt("accepted_offers"),
                        rs.getInt("rejected_offers"),
                        rs.getInt("expired_offers"),
                        rs.getString("latest_status"),
                        toInstant(rs.getObject("latest_created_at", OffsetDateTime.class)),
                        toInstant(rs.getObject("latest_expires_at", OffsetDateTime.class)),
                        toInstant(rs.getObject("latest_responded_at", OffsetDateTime.class))),
                orderId,
                orderId);
        return rows.getFirst();
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }
}
