package com.tomatolive.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

class IdentitySchemaMigrationTest {

    private static final String IDENTITY_MIGRATION_PATH =
            "db/migration/V1__create_identity_schema.sql";

    @Test
    void providesNonEmptyVersionedIdentitySchemaMigrationOnClasspath() throws IOException {
        ClassPathResource migration = new ClassPathResource(IDENTITY_MIGRATION_PATH);

        assertThat(migration.exists())
                .as("Expected Flyway migration %s to exist on classpath", IDENTITY_MIGRATION_PATH)
                .isTrue();

        String sql = migration.getContentAsString(StandardCharsets.UTF_8);
        assertThat(sql).isNotBlank();
    }
}
