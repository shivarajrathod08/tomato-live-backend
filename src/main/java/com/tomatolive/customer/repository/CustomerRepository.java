package com.tomatolive.customer.repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class CustomerRepository {

    private final JdbcTemplate jdbcTemplate;

    public CustomerRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(
            UUID id,
            UUID userId,
            String name,
            OffsetDateTime createdAt) {
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, name, created_at) VALUES (?, ?, ?, ?)",
                id,
                userId,
                name,
                createdAt);
    }

    public Optional<UUID> findIdByUserId(UUID userId) {
        List<UUID> ids = jdbcTemplate.query(
                "SELECT id FROM customers WHERE user_id = ?",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                userId);
        return ids.stream().findFirst();
    }
}
