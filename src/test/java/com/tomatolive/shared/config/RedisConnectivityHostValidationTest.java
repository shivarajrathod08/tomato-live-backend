package com.tomatolive.shared.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class RedisConnectivityHostValidationTest {

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "localhost", "LOCALHOST", "::1", "[::1]", " localhost "})
    void allowsLoopbackHosts(String host) {
        assertThat(RedisConnectivityIT.validateTestRedisHost(host))
                .isIn("127.0.0.1", "localhost", "::1");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "10.0.0.5", "redis.example.com", "0.0.0.0"})
    void rejectsNonLoopbackAndBlankHosts(String invalidHost) {
        assertThatThrownBy(() -> RedisConnectivityIT.validateTestRedisHost(invalidHost))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("TEST_REDIS_HOST");
    }
}
