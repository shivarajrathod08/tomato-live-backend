package com.tomatolive.order.repository;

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
}
