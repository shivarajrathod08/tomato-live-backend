package com.tomatolive.load;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.dispatch.repository.DispatchRepository;
import com.tomatolive.dispatch.service.DispatchService;
import com.tomatolive.shared.config.RedisConnectivityIT;
import com.tomatolive.shared.persistence.IdentitySchemaPostgresIT;
import java.net.URI;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@Tag("load")
@Tag("postgres")
@Tag("redis")
@EnabledIfEnvironmentVariable(named = "TEST_LOAD_ENABLED", matches = "true")
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+")
@EnabledIfEnvironmentVariable(named = "TEST_REDIS_HOST", matches = ".+")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=test-only-load-jwt-secret-value-at-least-32-bytes",
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=" + DispatchLoadIT.LOAD_WEBHOOK_SECRET,
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.eval.actors-enabled=true",
                "tomato.workers.enabled=true",
                "tomato.dispatch.max-radius-meters=10000",
                "spring.flyway.enabled=true"
        })
class DispatchLoadIT {

    static final String LOAD_WEBHOOK_SECRET = "test-only-load-webhook-secret-value";

    @DynamicPropertySource
    static void configureInfrastructure(DynamicPropertyRegistry registry) {
        String dbUrl = IdentitySchemaPostgresIT.validateTestDbUrl(requireEnv("TEST_DB_URL"));
        String dbUser = requireEnv("TEST_DB_USERNAME");
        String dbPass = requireEnv("TEST_DB_PASSWORD");
        String redisHost = RedisConnectivityIT.validateTestRedisHost(requireEnv("TEST_REDIS_HOST"));
        String redisPort = requireEnv("TEST_REDIS_PORT");
        String redisDb = optionalEnv("TEST_REDIS_DATABASE", "0");
        String redisTimeout = optionalEnv("TEST_REDIS_TIMEOUT_SECONDS", "5");
        String redisPass = System.getenv("TEST_REDIS_PASSWORD");

        registry.add("tomato.database.url", () -> dbUrl);
        registry.add("tomato.database.username", () -> dbUser);
        registry.add("tomato.database.password", () -> dbPass);
        registry.add("tomato.redis.host", () -> redisHost);
        registry.add("tomato.redis.port", () -> redisPort);
        registry.add("tomato.redis.database", () -> redisDb);
        registry.add("tomato.redis.timeout-seconds", () -> redisTimeout);
        if (redisPass != null && !redisPass.isBlank()) {
            registry.add("tomato.redis.password", () -> redisPass);
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoSpyBean
    private DispatchService dispatchService;

    @MockitoSpyBean
    private DispatchRepository dispatchRepository;

    @Test
    void executesOneHundredRidersThreeHundredOrdersTwoMinuteHttpWorkloadWithZeroInvariantViolations()
            throws Exception {
        DispatchRecoveryObserver observer = new DispatchRecoveryObserver();
        observer.attach(dispatchService, dispatchRepository);

        DispatchLoadConfig config = DispatchLoadConfig.defaultLocalConfig(
                URI.create("http://127.0.0.1:" + port));
        DispatchLoadRunner runner = new DispatchLoadRunner(
                config, LOAD_WEBHOOK_SECRET, jdbcTemplate, objectMapper, observer);
        Path reportPath = Path.of("target", "load-reports", "dispatch-load-report.json");

        DispatchLoadRunner.LoadRunOutcome outcome = runner.runAndWriteReport(reportPath);
        DispatchLoadReport report = outcome.report();

        assertThat(report.requestedOrders()).isEqualTo(300);
        assertThat(report.completedSubmissions() + report.unresolvedSubmissions()).isEqualTo(300);
        assertThat(report.successfulSubmissions()).isEqualTo(300);
        assertThat(report.uniqueOrderIds()).isEqualTo(report.successfulSubmissions());
        assertThat(report.recoveryCyclesObserved()).isGreaterThan(0);
        assertThat(report.drainComplete()).isTrue();
        assertThat(report.pendingOffersAtReport()).isZero();
        assertThat(report.activeAssignmentsAtReport()).isZero();
        assertThat(report.duplicateActiveAssignments()).isZero();
        assertThat(report.riderCapacityViolations()).isZero();
        assertThat(report.failedInvariants()).isZero();
        assertThat(outcome.overallPassed()).isTrue();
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
