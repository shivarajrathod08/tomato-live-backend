package com.tomatolive.order.repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class MenuItemRepository {

    private final JdbcTemplate jdbcTemplate;

    public MenuItemRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(
            UUID id,
            UUID restaurantId,
            String name,
            BigDecimal price,
            boolean available,
            OffsetDateTime createdAt) {
        jdbcTemplate.update(
                "INSERT INTO menu_items (id, restaurant_id, name, price, available, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                id,
                restaurantId,
                name,
                price,
                available,
                createdAt,
                createdAt);
    }

    public List<MenuItem> findByIds(List<UUID> itemIds) {
        if (itemIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(", ", Collections.nCopies(itemIds.size(), "?"));
        return jdbcTemplate.query(
                "SELECT id, restaurant_id, name, price, available FROM menu_items WHERE id IN (" + placeholders + ")",
                (resultSet, rowNum) -> new MenuItem(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("restaurant_id", UUID.class),
                        resultSet.getString("name"),
                        resultSet.getBigDecimal("price"),
                        resultSet.getBoolean("available")),
                itemIds.toArray());
    }

    public List<MenuItem> findByRestaurantId(UUID restaurantId) {
        return jdbcTemplate.query(
                "SELECT id, restaurant_id, name, price, available FROM menu_items "
                        + "WHERE restaurant_id = ? ORDER BY name ASC, id ASC",
                (resultSet, rowNum) -> new MenuItem(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("restaurant_id", UUID.class),
                        resultSet.getString("name"),
                        resultSet.getBigDecimal("price"),
                        resultSet.getBoolean("available")),
                restaurantId);
    }
}
