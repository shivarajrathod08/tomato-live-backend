package com.tomatolive.auth.repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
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

    public Optional<UserCredentials> findByEmail(String normalizedEmail) {
        List<UserCredentials> users = jdbcTemplate.query(
                "SELECT id, email, password_hash, role FROM users WHERE LOWER(email) = ?",
                (resultSet, rowNum) -> new UserCredentials(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("email"),
                        resultSet.getString("password_hash"),
                        resultSet.getString("role")),
                normalizedEmail);
        return users.stream().findFirst();
    }
}
