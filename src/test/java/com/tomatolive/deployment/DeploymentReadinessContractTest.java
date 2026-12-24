package com.tomatolive.deployment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tomatolive.order.dto.OrderTrackingEvent;
import com.tomatolive.order.repository.OrderRepository;
import com.tomatolive.order.service.OrderTrackingBroadcaster;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class DeploymentReadinessContractTest {

    private static final Path ENV_EXAMPLE = Path.of(".env.example");
    private static final Path APPLICATION_YML = Path.of("src/main/resources/application.yml");
    private static final Path DOCKERFILE = Path.of("Dockerfile");
    private static final Path DOCKER_COMPOSE = Path.of("docker-compose.yml");
    private static final Path README = Path.of("README.md");

    @Test
    void envExampleMapsOnlyRealApplicationPropertiesWithSafeDefaults() throws IOException {
        Map<String, String> envEntries = parseEnvFile(ENV_EXAMPLE);
        String applicationYaml = Files.readString(APPLICATION_YML, StandardCharsets.UTF_8);

        assertThat(envEntries).doesNotContainKey("DISPATCH_RADIUS_KM");
        assertThat(envEntries).containsKeys(
                "DISPATCH_MAX_RADIUS_METERS",
                "REDIS_DATABASE",
                "REDIS_TIMEOUT_SECONDS",
                "WORKERS_ENABLED",
                "EVAL_ACTORS_ENABLED");
        assertThat(envEntries.get("EVAL_ACTORS_ENABLED")).isEqualTo("false");
        assertThat(envEntries.get("WORKERS_ENABLED")).isEqualTo("false");
        assertThat(envEntries.get("REDIS_TIMEOUT_SECONDS")).isNotBlank();

        List<String> unboundKeys = envEntries.keySet().stream()
                .filter(key -> !applicationYaml.contains("${" + key))
                .toList();
        assertThat(unboundKeys)
                .as("Environment variables in .env.example not bound in application.yml")
                .isEmpty();
    }

    @Test
    void applicationYamlUsesSafeDefaultsForSecretsEvalFlagAndPort() throws IOException {
        String applicationYaml = Files.readString(APPLICATION_YML, StandardCharsets.UTF_8);

        assertThat(applicationYaml).contains("port: ${PORT:${SERVER_PORT:8080}}");
        assertThat(applicationYaml).contains("jwt-secret: ${JWT_SECRET:}");
        assertThat(applicationYaml).contains("webhook-secret: ${PAYMENT_WEBHOOK_SECRET:}");
        assertThat(applicationYaml).contains("password: ${DB_PASSWORD:}");
        assertThat(applicationYaml).contains("actors-enabled: ${EVAL_ACTORS_ENABLED:false}");
        assertThat(applicationYaml).contains("enabled: ${WORKERS_ENABLED:false}");
    }

    @Test
    void requiredDeploymentFilesExistWithEssentialStructure() throws IOException {
        assertThat(DOCKERFILE).as("Dockerfile must exist").exists();
        assertThat(DOCKER_COMPOSE).as("docker-compose.yml must exist").exists();
        assertThat(README).as("README.md must exist").exists();

        String dockerfile = Files.readString(DOCKERFILE, StandardCharsets.UTF_8);
        assertThat(dockerfile).contains("FROM").contains("EXPOSE");
        assertThat(dockerfile.contains("ENTRYPOINT") || dockerfile.contains("CMD")).isTrue();

        String compose = Files.readString(DOCKER_COMPOSE, StandardCharsets.UTF_8);
        assertThat(compose).contains("postgres").contains("redis");

        String readme = Files.readString(README, StandardCharsets.UTF_8);
        assertThat(readme)
                .contains("/actuator/health")
                .contains("/docs")
                .contains("/api/auth/login")
                .contains("/api/eval/actors")
                .contains("X-Signature");
    }

    @Test
    void orderTrackingBroadcasterCompletesActiveSubscribersOnDestroy() throws Exception {
        UUID orderId = UUID.randomUUID();
        OrderRepository orderRepository = mock(OrderRepository.class);
        when(orderRepository.findTrackingSnapshot(orderId))
                .thenReturn(Optional.of(new OrderTrackingEvent(orderId, "PLACED", null, null, null, null)));

        OrderTrackingBroadcaster broadcaster = new OrderTrackingBroadcaster(orderRepository);
        SseEmitter emitter = broadcaster.subscribe(orderId);
        AtomicBoolean completed = new AtomicBoolean();
        emitter.onCompletion(() -> completed.set(true));

        assertThat(broadcaster).isInstanceOf(DisposableBean.class);
        ((DisposableBean) broadcaster).destroy();
        assertThat(completed.get()).isTrue();
    }

    private Map<String, String> parseEnvFile(Path path) throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        for (String rawLine : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq > 0) {
                entries.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        }
        return entries;
    }
}
