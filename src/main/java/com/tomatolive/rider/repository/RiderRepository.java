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
