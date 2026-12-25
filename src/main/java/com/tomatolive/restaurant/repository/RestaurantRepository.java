package com.tomatolive.restaurant.repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RestaurantRepository {

    private final JdbcTemplate jdbcTemplate;

    public RestaurantRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(
            UUID id,
            UUID userId,
            String name,
            double latitude,
            double longitude,
            OffsetDateTime createdAt) {
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                id,
                userId,
                name,
                latitude,
                longitude,
                createdAt);
    }

    public Optional<UUID> findIdByUserId(UUID userId) {
        List<UUID> ids = jdbcTemplate.query(
                "SELECT id FROM restaurants WHERE user_id = ?",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                userId);
        return ids.stream().findFirst();
    }

    public boolean existsById(UUID restaurantId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM restaurants WHERE id = ?",
                Integer.class,
                restaurantId);
        return count != null && count > 0;
    }
}
