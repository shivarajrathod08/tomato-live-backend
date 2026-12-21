package com.tomatolive.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class IdentitySchemaPostgresUrlValidationTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc:postgresql://127.0.0.1:55432/tomato_live_test",
            "jdbc:postgresql://localhost:5432/tomato_live_test",
            "jdbc:postgresql://[::1]:55432/tomato_live_test",
            "jdbc:postgresql://LOCALHOST:55432/tomato_live_test?sslmode=disable"
    })
    void acceptsAllowedLoopbackUrlsForTomatoLiveTestDatabase(String url) {
        assertThat(IdentitySchemaPostgresIT.validateTestDbUrl(url)).isEqualTo(url);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc:postgresql://prod.example.com:5432/tomato_live_test",
            "jdbc:postgresql://192.168.1.10:5432/tomato_live_test",
            "jdbc:postgresql://localhost.evil.com:5432/tomato_live_test",
            "jdbc:postgresql://127.0.0.1:55432/postgres",
            "jdbc:postgresql://127.0.0.1:55432/tomato_live",
            "jdbc:postgresql://127.0.0.1:55432/tomato_live_test_prod",
            "jdbc:postgresql://127.0.0.1:55432/tomato_live_test/extra",
            "jdbc:postgresql://127.0.0.1:55432/",
            "jdbc:mysql://127.0.0.1:3306/tomato_live_test",
            "jdbc:postgresql://[::1]:notaport/tomato_live_test",
            "jdbc:postgresql://user:secret-pass@127.0.0.1:55432/tomato_live_test",
            "   "
    })
    void rejectsUnsafeOrMalformedUrlsWithoutExposingCredentials(String url) {
        assertThatThrownBy(() -> IdentitySchemaPostgresIT.validateTestDbUrl(url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("secret-pass")
                .hasMessageNotContaining("prod.example.com");
    }
}
