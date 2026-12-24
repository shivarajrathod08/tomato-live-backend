package com.tomatolive.rider.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RiderRepository {

    private final JdbcTemplate jdbcTemplate;

    public RiderRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(
            UUID id,
            UUID userId,
            String name,
            int capacity,
            boolean available,
            double latitude,
            double longitude,
            OffsetDateTime locationUpdatedAt,
            OffsetDateTime createdAt) {
        jdbcTemplate.update(
                "INSERT INTO riders (id, user_id, name, capacity, active_assignments, reserved_offers, "
                        + "available, last_latitude, last_longitude, location_updated_at, created_at) "
                        + "VALUES (?, ?, ?, ?, 0, 0, ?, ?, ?, ?, ?)",
                id,
                userId,
                name,
                capacity,
                available,
                latitude,
                longitude,
                locationUpdatedAt,
                createdAt);
    }

    public Optional<RiderStateSnapshot> updateAvailabilityByUserId(UUID userId, boolean available) {
        List<RiderStateSnapshot> updated = jdbcTemplate.query(
                "UPDATE riders "
                        + "SET available = ? "
                        + "WHERE user_id = ? "
                        + "RETURNING id, available, last_latitude, last_longitude, location_updated_at",
                this::mapSnapshot,
                available,
                userId);
        return updated.stream().findFirst();
    }

    public Optional<UUID> findIdByUserId(UUID userId) {
        List<UUID> ids = jdbcTemplate.query(
                "SELECT id FROM riders WHERE user_id = ?",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                userId);
        return ids.stream().findFirst();
    }

    public boolean existsById(UUID riderId) {
        List<Integer> matches = jdbcTemplate.query(
                "SELECT 1 FROM riders WHERE id = ?",
                (resultSet, rowNum) -> resultSet.getInt(1),
                riderId);
        return !matches.isEmpty();
    }

    public Optional<RiderStateSnapshot> updateLocationByUserId(
            UUID userId,
            double latitude,
            double longitude,
            OffsetDateTime locationUpdatedAt) {
        List<RiderStateSnapshot> updated = jdbcTemplate.query(
                "UPDATE riders "
                        + "SET last_latitude = ?, last_longitude = ?, location_updated_at = ? "
                        + "WHERE user_id = ? "
                        + "RETURNING id, available, last_latitude, last_longitude, location_updated_at",
                this::mapSnapshot,
                latitude,
                longitude,
                locationUpdatedAt,
                userId);
        return updated.stream().findFirst();
    }

    public Optional<RiderStateSnapshot> updateLocationByIdAndUserId(
            UUID riderId,
            UUID userId,
            double latitude,
            double longitude,
            OffsetDateTime locationUpdatedAt) {
        List<RiderStateSnapshot> updated = jdbcTemplate.query(
                "UPDATE riders "
                        + "SET last_latitude = ?, last_longitude = ?, location_updated_at = ? "
                        + "WHERE id = ? AND user_id = ? "
                        + "RETURNING id, available, last_latitude, last_longitude, location_updated_at",
                this::mapSnapshot,
                latitude,
                longitude,
                locationUpdatedAt,
                riderId,
                userId);
        return updated.stream().findFirst();
    }

    private RiderStateSnapshot mapSnapshot(ResultSet resultSet, int rowNum) throws SQLException {
        OffsetDateTime updatedAt = resultSet.getObject("location_updated_at", OffsetDateTime.class);
        return new RiderStateSnapshot(
                resultSet.getObject("id", UUID.class),
                resultSet.getBoolean("available"),
                resultSet.getObject("last_latitude", Double.class),
                resultSet.getObject("last_longitude", Double.class),
                updatedAt == null ? null : updatedAt.toInstant());
    }
}
