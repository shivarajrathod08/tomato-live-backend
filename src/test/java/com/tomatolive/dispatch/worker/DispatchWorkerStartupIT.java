package com.tomatolive.dispatch.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomatolive.TomatoLiveApplication;
import com.tomatolive.shared.config.RedisConnectivityIT;
import com.tomatolive.shared.messaging.DispatchStreamConsumer;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

@Tag("postgres")
@Tag("redis")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+")
@EnabledIfEnvironmentVariable(named = "TEST_REDIS_HOST", matches = ".+")
class DispatchWorkerStartupIT {

    @Test
    void startsWithoutWorkersWhenDisabledAndReportsHealthy() throws Exception {
        try (ConfigurableApplicationContext context = startApp(false)) {
            assertThat(context.getBeansOfType(DispatchWorkerScheduler.class)).isEmpty();
            assertThat(context.getBeansOfType(DispatchStreamConsumer.class)).isEmpty();
            assertHealthUp(context);
        }
    }

    @Test
    void startsWorkersWhenEnabledReportsHealthyAndStopsGracefully() throws Exception {
        DispatchWorkerScheduler scheduler;
        try (ConfigurableApplicationContext context = startApp(true)) {
            scheduler = context.getBean(DispatchWorkerScheduler.class);
            assertThat(scheduler.isRunning()).isTrue();
            assertThat(context.getBean(DispatchStreamConsumer.class)).isNotNull();
            assertHealthUp(context);
        }
        assertThat(scheduler.isRunning()).isFalse();
    }

    private ConfigurableApplicationContext startApp(boolean workersEnabled) {
        String dbUrl = IdentitySchemaPostgresIT.validateTestDbUrl(requireEnv("TEST_DB_URL"));
        String dbUser = requireEnv("TEST_DB_USERNAME");
        String dbPass = requireEnv("TEST_DB_PASSWORD");
        String redisHost = RedisConnectivityIT.validateTestRedisHost(requireEnv("TEST_REDIS_HOST"));
        String redisPort = requireEnv("TEST_REDIS_PORT");
        String redisDb = optionalEnv("TEST_REDIS_DATABASE", "0");
        String redisTimeout = optionalEnv("TEST_REDIS_TIMEOUT_SECONDS", "5");
        String redisPass = System.getenv("TEST_REDIS_PASSWORD");

        SpringApplication application = new SpringApplication(TomatoLiveApplication.class);
        return application.run(
                "--server.port=0",
                "--tomato.security.jwt-secret=test-only-jwt-secret-value-at-least-32-bytes",
                "--tomato.security.jwt-expiration-seconds=3600",
                "--tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "--tomato.payment.webhook-tolerance-seconds=300",
                "--tomato.database.url=" + dbUrl,
                "--tomato.database.username=" + dbUser,
                "--tomato.database.password=" + dbPass,
                "--tomato.redis.host=" + redisHost,
                "--tomato.redis.port=" + redisPort,
                "--tomato.redis.database=" + redisDb,
                "--tomato.redis.timeout-seconds=" + redisTimeout,
                "--tomato.redis.password=" + (redisPass == null ? "" : redisPass),
                "--tomato.workers.enabled=" + workersEnabled,
                "--spring.flyway.enabled=true");
    }

    private void assertHealthUp(ConfigurableApplicationContext context) throws Exception {
        int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"UP\"");
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return value;
    }

    private static String optionalEnv(String name, String defaultValue) {
        String value = System.getenv(name);
        return (value == null || value.isBlank()) ? defaultValue : value;
    }
}
