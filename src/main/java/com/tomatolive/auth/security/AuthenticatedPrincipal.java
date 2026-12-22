package com.tomatolive.auth.security;

import java.security.Principal;
import java.util.UUID;

public record AuthenticatedPrincipal(UUID userId, String role) implements Principal {

    @Override
    public String getName() {
        return userId.toString();
    }
}
