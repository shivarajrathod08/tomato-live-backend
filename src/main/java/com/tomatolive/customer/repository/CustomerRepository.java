package com.tomatolive.customer.repository;

import java.time.OffsetDateTime;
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
}
