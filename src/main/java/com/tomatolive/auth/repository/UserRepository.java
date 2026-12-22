package com.tomatolive.auth.repository;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class UserRepository {

    private final JdbcTemplate jdbcTemplate;

    public UserRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(
            UUID id,
            String normalizedEmail,
            String passwordHash,
            String role,
            OffsetDateTime createdAt) {
        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, created_at) VALUES (?, ?, ?, ?, ?)",
                id,
                normalizedEmail,
                passwordHash,
                role,
                createdAt);
    }
}
