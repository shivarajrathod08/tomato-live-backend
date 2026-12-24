package com.tomatolive.shared.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

@Configuration
public class RedisConfiguration {

    @Bean
    LettuceConnectionFactory redisConnectionFactory(RedisProperties properties) {
        RedisStandaloneConfiguration standaloneConfiguration =
                new RedisStandaloneConfiguration(properties.host(), properties.port());
        standaloneConfiguration.setDatabase(properties.database());
        if (properties.password() != null && !properties.password().isBlank()) {
            standaloneConfiguration.setPassword(RedisPassword.of(properties.password()));
        }

        Duration timeout = Duration.ofSeconds(properties.timeoutSeconds());
        ClientOptions clientOptions = ClientOptions.builder()
                .socketOptions(SocketOptions.builder().connectTimeout(timeout).build())
                .build();
        LettuceClientConfiguration clientConfiguration = LettuceClientConfiguration.builder()
                .clientOptions(clientOptions)
                .commandTimeout(timeout)
                .build();

        return new LettuceConnectionFactory(standaloneConfiguration, clientConfiguration);
    }
}
