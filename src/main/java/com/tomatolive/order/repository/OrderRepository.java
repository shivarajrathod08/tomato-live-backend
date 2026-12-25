package com.tomatolive.order.repository;

import com.tomatolive.order.dto.OrderItemResponse;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OrderRepository {

    private final JdbcTemplate jdbcTemplate;

    public OrderRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean insertIfAbsent(OrderRecord order) {
        List<UUID> inserted = jdbcTemplate.query(
                "INSERT INTO orders ("
                        + "id, customer_id, restaurant_id, status, payment_status, "
                        + "total_amount, delivery_latitude, delivery_longitude, "
                        + "idempotency_key, request_fingerprint, response_snapshot, "
                        + "created_at, updated_at"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?) "
                        + "ON CONFLICT (customer_id, idempotency_key) DO NOTHING "
                        + "RETURNING id",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                order.id(),
                order.customerId(),
                order.restaurantId(),
                order.status(),
                order.paymentStatus(),
                order.totalAmount(),
                order.deliveryLatitude(),
                order.deliveryLongitude(),
                order.idempotencyKey(),
                order.requestFingerprint(),
                order.responseSnapshot(),
                order.createdAt(),
                order.updatedAt());
        return !inserted.isEmpty();
    }

    public Optional<ExistingOrderSnapshot> findByCustomerAndIdempotencyKey(
            UUID customerId, String idempotencyKey) {
        List<ExistingOrderSnapshot> rows = jdbcTemplate.query(
                "SELECT id, request_fingerprint, response_snapshot::text AS response_snapshot "
                        + "FROM orders WHERE customer_id = ? AND idempotency_key = ?",
                (resultSet, rowNum) -> new ExistingOrderSnapshot(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("request_fingerprint"),
                        resultSet.getString("response_snapshot")),
                customerId,
                idempotencyKey);
        return rows.stream().findFirst();
    }

    public void insertItem(OrderItemRecord item) {
        jdbcTemplate.update(
                "INSERT INTO order_items (id, order_id, item_name, quantity, unit_price, line_total) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                item.id(),
                item.orderId(),
                item.itemName(),
                item.quantity(),
                item.unitPrice(),
                item.lineTotal());
    }

    public void insertInitialStatusHistory(
            UUID id,
            UUID orderId,
            UUID changedByUserId,
            OffsetDateTime occurredAt) {
        jdbcTemplate.update(
                "INSERT INTO order_status_history (id, order_id, from_status, to_status, changed_by_user_id, occurred_at) "
                        + "VALUES (?, ?, NULL, 'PLACED', ?, ?)",
                id,
                orderId,
                changedByUserId,
                occurredAt);
    }

    public Optional<OrderPaymentSnapshot> findForPaymentUpdate(UUID orderId) {
        List<OrderPaymentSnapshot> rows = jdbcTemplate.query(
                "SELECT id, restaurant_id, status, total_amount, currency, payment_status "
                        + "FROM orders WHERE id = ? FOR UPDATE",
                (resultSet, rowNum) -> new OrderPaymentSnapshot(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("restaurant_id", UUID.class),
                        resultSet.getString("status"),
                        resultSet.getBigDecimal("total_amount"),
                        resultSet.getString("currency"),
                        resultSet.getString("payment_status")),
                orderId);
        return rows.stream().findFirst();
    }

    public int updatePaymentStatus(UUID orderId, String paymentStatus, OffsetDateTime updatedAt) {
        return jdbcTemplate.update(
                "UPDATE orders SET payment_status = ?, updated_at = ? WHERE id = ?",
                paymentStatus,
                updatedAt,
                orderId);
    }

    public Optional<OrderReadinessSnapshot> findForReadinessUpdate(UUID orderId) {
        List<OrderReadinessSnapshot> rows = jdbcTemplate.query(
                "SELECT id, restaurant_id, status, payment_status FROM orders WHERE id = ? FOR UPDATE",
                (resultSet, rowNum) -> new OrderReadinessSnapshot(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("restaurant_id", UUID.class),
                        resultSet.getString("status"),
                        resultSet.getString("payment_status")),
                orderId);
        return rows.stream().findFirst();
    }

    public int updateStatus(UUID orderId, String status, OffsetDateTime updatedAt) {
        return jdbcTemplate.update(
                "UPDATE orders SET status = ?, updated_at = ? WHERE id = ?",
                status,
                updatedAt,
                orderId);
    }

    public void insertStatusHistory(
            UUID id,
            UUID orderId,
            String fromStatus,
            String toStatus,
            UUID changedByUserId,
            OffsetDateTime occurredAt) {
        jdbcTemplate.update(
                "INSERT INTO order_status_history (id, order_id, from_status, to_status, changed_by_user_id, occurred_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                id,
                orderId,
                fromStatus,
                toStatus,
                changedByUserId,
                occurredAt);
    }

    public Optional<OrderDetailSnapshot> findById(UUID orderId) {
        List<OrderDetailSnapshot> rows = jdbcTemplate.query(
                "SELECT id, customer_id, restaurant_id, status, payment_status, total_amount, "
                        + "delivery_latitude, delivery_longitude, created_at "
                        + "FROM orders WHERE id = ?",
                (resultSet, rowNum) -> new OrderDetailSnapshot(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("customer_id", UUID.class),
                        resultSet.getObject("restaurant_id", UUID.class),
                        resultSet.getString("status"),
                        resultSet.getString("payment_status"),
                        resultSet.getBigDecimal("total_amount"),
                        resultSet.getDouble("delivery_latitude"),
                        resultSet.getDouble("delivery_longitude"),
                        resultSet.getObject("created_at", OffsetDateTime.class).toInstant()),
                orderId);
        return rows.stream().findFirst();
    }

    public List<OrderItemResponse> findItemsByOrderId(UUID orderId) {
        return jdbcTemplate.query(
                "SELECT item_name, quantity, unit_price, line_total "
                        + "FROM order_items WHERE order_id = ? ORDER BY item_name ASC, id ASC",
                (resultSet, rowNum) -> new OrderItemResponse(
                        resultSet.getString("item_name"),
                        resultSet.getInt("quantity"),
                        resultSet.getBigDecimal("unit_price"),
                        resultSet.getBigDecimal("line_total")),
                orderId);
    }

    public Optional<ActiveAssignmentSnapshot> findActiveRiderAssignmentForUpdate(UUID orderId) {
        List<ActiveAssignmentSnapshot> rows = jdbcTemplate.query(
                "SELECT id, rider_id FROM rider_assignments "
                        + "WHERE order_id = ? AND status = 'ACTIVE' "
                        + "FOR UPDATE",
                (resultSet, rowNum) -> new ActiveAssignmentSnapshot(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("rider_id", UUID.class)),
                orderId);
        return rows.stream().findFirst();
    }

    public boolean hasRiderAssignmentForOrder(UUID orderId, UUID riderId) {
        Boolean exists = jdbcTemplate.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM rider_assignments "
                        + "WHERE order_id = ? AND rider_id = ? AND status IN ('ACTIVE', 'COMPLETED'))",
                Boolean.class,
                orderId,
                riderId);
        return Boolean.TRUE.equals(exists);
    }

    public int completeAssignment(UUID assignmentId, OffsetDateTime releasedAt) {
        return jdbcTemplate.update(
                "UPDATE rider_assignments SET status = 'COMPLETED', released_at = ? "
                        + "WHERE id = ? AND status = 'ACTIVE'",
                releasedAt,
                assignmentId);
    }

    public int decrementActiveAssignments(UUID riderId) {
        return jdbcTemplate.update(
                "UPDATE riders SET active_assignments = active_assignments - 1 "
                        + "WHERE id = ? AND active_assignments > 0",
                riderId);
    }

    public Optional<OrderTrackingSnapshot> findTrackingSnapshot(UUID orderId) {
        List<OrderTrackingSnapshot> rows = jdbcTemplate.query(
                "SELECT o.id, o.status, ra.rider_id, r.last_latitude, r.last_longitude, r.location_updated_at, "
                        + "rest.latitude AS restaurant_latitude, rest.longitude AS restaurant_longitude, "
                        + "o.delivery_latitude, o.delivery_longitude "
                        + "FROM orders o "
                        + "JOIN restaurants rest ON rest.id = o.restaurant_id "
                        + "LEFT JOIN rider_assignments ra "
                        + "ON ra.order_id = o.id AND ra.status IN ('ACTIVE', 'COMPLETED') "
                        + "LEFT JOIN riders r ON r.id = ra.rider_id "
                        + "WHERE o.id = ? "
                        + "ORDER BY CASE WHEN ra.status = 'ACTIVE' THEN 0 ELSE 1 END, ra.assigned_at DESC "
                        + "LIMIT 1",
                (resultSet, rowNum) -> {
                    OffsetDateTime updatedAt = resultSet.getObject("location_updated_at", OffsetDateTime.class);
                    return new OrderTrackingSnapshot(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getString("status"),
                            resultSet.getObject("rider_id", UUID.class),
                            resultSet.getObject("last_latitude", Double.class),
                            resultSet.getObject("last_longitude", Double.class),
                            updatedAt == null ? null : updatedAt.toInstant(),
                            resultSet.getObject("restaurant_latitude", Double.class),
                            resultSet.getObject("restaurant_longitude", Double.class),
                            resultSet.getObject("delivery_latitude", Double.class),
                            resultSet.getObject("delivery_longitude", Double.class));
                },
                orderId);
        return rows.stream().findFirst();
    }

    public record OrderTrackingSnapshot(
            UUID orderId,
            String status,
            UUID riderId,
            Double riderLat,
            Double riderLng,
            Instant locationUpdatedAt,
            Double restaurantLat,
            Double restaurantLng,
            Double deliveryLat,
            Double deliveryLng) {
    }

    public List<UUID> findActiveOrderIdsByRiderId(UUID riderId) {
        return jdbcTemplate.query(
                "SELECT order_id FROM rider_assignments WHERE rider_id = ? AND status = 'ACTIVE'",
                (resultSet, rowNum) -> resultSet.getObject("order_id", UUID.class),
                riderId);
    }

    public record OrderDetailSnapshot(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            String status,
            String paymentStatus,
            BigDecimal totalAmount,
            double deliveryLatitude,
            double deliveryLongitude,
            Instant createdAt) {
    }

    public record ActiveAssignmentSnapshot(UUID id, UUID riderId) {
    }
}
