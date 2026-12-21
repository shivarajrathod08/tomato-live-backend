package com.tomatolive.shared.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "tomato.database")
public record DatabaseProperties(
        @NotBlank(message = "Database URL must not be blank.")
        String url,
        @NotBlank(message = "Database username must not be blank.")
        String username,
        @NotBlank(message = "Database password must not be blank.")
        String password) {

    private static final String POSTGRES_JDBC_PREFIX = "jdbc:postgresql://";

    @AssertTrue(message = "Database URL must start with jdbc:postgresql://")
    public boolean isPostgresJdbcUrl() {
        if (url == null || url.isBlank()) {
            return true;
        }
        return url.startsWith(POSTGRES_JDBC_PREFIX);
    }

    @Override
    public String toString() {
        return "DatabaseProperties[url=" + url
                + ", username=" + username
                + ", password=[REDACTED]]";
    }
}
