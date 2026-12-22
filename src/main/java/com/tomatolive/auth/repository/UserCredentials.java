package com.tomatolive.auth.repository;

import java.util.UUID;

public record UserCredentials(
        UUID id,
        String email,
        String passwordHash,
        String role) {

    @Override
    public String toString() {
        return "UserCredentials[id=" + id
                + ", email=" + email
                + ", passwordHash=[REDACTED]"
                + ", role=" + role + "]";
    }
}
