package com.tomatolive.deployment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tomatolive.order.repository.OrderRepository;
import com.tomatolive.order.repository.OrderRepository.OrderTrackingSnapshot;
import com.tomatolive.order.service.EtaCalculator;
import com.tomatolive.order.service.OrderTrackingBroadcaster;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.yaml.snakeyaml.Yaml;

class DeploymentReadinessContractTest {

    private static final Path ENV_EXAMPLE = Path.of(".env.example");
    private static final Path APPLICATION_YML = Path.of("src/main/resources/application.yml");
    private static final Path DOCKERFILE = Path.of("Dockerfile");
    private static final Path DOCKER_COMPOSE = Path.of("docker-compose.yml");
    private static final Path RENDER_YAML = Path.of("render.yaml");
    private static final Path README = Path.of("README.md");
    private static final Path ARCHITECTURE = Path.of("ARCHITECTURE.md");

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
                .thenReturn(Optional.of(new OrderTrackingSnapshot(
                        orderId, "PLACED", null, null, null, null, 17.40, 78.50, 17.42, 78.52)));

        OrderTrackingBroadcaster broadcaster = new OrderTrackingBroadcaster(
                orderRepository, new EtaCalculator(), Clock.fixed(Instant.parse("2026-12-25T12:00:00Z"), ZoneOffset.UTC));
        SseEmitter emitter = broadcaster.subscribe(orderId);
        AtomicBoolean completed = new AtomicBoolean();
        emitter.onCompletion(() -> completed.set(true));

        assertThat(broadcaster).isInstanceOf(DisposableBean.class);
        ((DisposableBean) broadcaster).destroy();
        assertThat(completed.get()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void renderBlueprintUsesOnlyFreePlansAndBindsRealApplicationProperties() throws IOException {
        assertThat(RENDER_YAML).as("render.yaml must exist").exists();

        Map<String, Object> blueprint = new Yaml().load(Files.readString(RENDER_YAML, StandardCharsets.UTF_8));
        assertThat(blueprint).containsOnlyKeys("services");

        List<Map<String, Object>> services = (List<Map<String, Object>>) blueprint.get("services");
        assertThat(services).hasSize(2);

        Map<String, Object> kv = services.stream()
                .filter(service -> "keyvalue".equals(service.get("type")))
                .findFirst()
                .orElseThrow();
        assertThat(kv.get("name")).isEqualTo("tomato-live-redis");
        assertThat(kv.get("plan")).isEqualTo("free");
        assertThat(kv.get("maxmemoryPolicy")).isEqualTo("noeviction");
        assertThat((List<?>) kv.get("ipAllowList")).isEmpty();

        Map<String, Object> web = services.stream()
                .filter(service -> "web".equals(service.get("type")))
                .findFirst()
                .orElseThrow();
        assertThat(web.get("name")).isEqualTo("tomato-live-backend");
        assertThat(web.get("runtime")).isEqualTo("docker");
        assertThat(web.get("plan")).isEqualTo("free");
        assertThat(web.get("dockerfilePath")).isEqualTo("./Dockerfile");
        assertThat(web.get("healthCheckPath")).isEqualTo("/actuator/health");

        String applicationYaml = Files.readString(APPLICATION_YML, StandardCharsets.UTF_8);
        List<Map<String, Object>> envVars = (List<Map<String, Object>>) web.get("envVars");
        Map<String, Map<String, Object>> envByKey = new LinkedHashMap<>();
        for (Map<String, Object> entry : envVars) {
            envByKey.put((String) entry.get("key"), entry);
        }

        assertThat(envByKey).doesNotContainKey("SERVER_PORT");
        List<String> unboundKeys = envByKey.keySet().stream()
                .filter(key -> !applicationYaml.contains("${" + key))
                .toList();
        assertThat(unboundKeys).isEmpty();

        assertThat(envByKey.get("DB_URL")).containsEntry("sync", false);
        assertThat(envByKey.get("DB_USERNAME")).containsEntry("sync", false);
        assertThat(envByKey.get("DB_PASSWORD")).containsEntry("sync", false);
        assertThat(envByKey.get("PAYMENT_WEBHOOK_SECRET")).containsEntry("sync", false);
        assertThat(envByKey.get("JWT_SECRET")).containsEntry("generateValue", true);
        assertThat(envByKey.get("EVAL_ACTORS_ENABLED")).containsEntry("value", "false");
        assertThat(envByKey.get("WORKERS_ENABLED")).containsEntry("value", "true");
        assertThat(envByKey.get("REDIS_PASSWORD")).containsEntry("value", "");
        assertThat(envByKey.get("REDIS_DATABASE")).containsEntry("value", "0");
        assertThat(envByKey.get("REDIS_TIMEOUT_SECONDS")).containsEntry("value", "5");
        assertThat(envByKey.get("GEMINI_API_KEY")).containsEntry("sync", false);
        assertThat(envByKey.get("SUPPORT_AI_MODEL")).containsEntry("value", "gemini-3.5-flash-lite");

        Map<String, Object> redisHostRef = (Map<String, Object>) envByKey.get("REDIS_HOST").get("fromService");
        Map<String, Object> redisPortRef = (Map<String, Object>) envByKey.get("REDIS_PORT").get("fromService");
        assertThat(redisHostRef)
                .containsEntry("type", "keyvalue")
                .containsEntry("name", "tomato-live-redis")
                .containsEntry("property", "host");
        assertThat(redisPortRef)
                .containsEntry("type", "keyvalue")
                .containsEntry("name", "tomato-live-redis")
                .containsEntry("property", "port");
    }

    @Test
    void submissionDocumentationMatchesImplementedContractsAndAvoidsStaleClaims() throws IOException {
        assertThat(ARCHITECTURE).as("ARCHITECTURE.md must exist").exists();

        String readme = Files.readString(README, StandardCharsets.UTF_8);
        String architecture = Files.readString(ARCHITECTURE, StandardCharsets.UTF_8);
        Map<String, String> envEntries = parseEnvFile(ENV_EXAMPLE);

        long topLevelHeadings = readme.lines()
                .filter(line -> line.startsWith("## "))
                .count();
        assertThat(topLevelHeadings).isEqualTo(6);

        assertThat(readme)
                .contains("ARCHITECTURE.md")
                .contains("PAYMENT_REQUIRED")
                .contains("0`–`100")
                .contains("capacity")
                .contains("eta_minutes")
                .contains("eta_available")
                .contains("etaAvailable")
                .contains("etaMinutes")
                .contains("gemini-3.5-flash-lite")
                .contains("AI Usage Log")
                .contains("https://tomato-live-backend-md4k.onrender.com")
                .contains("M1")
                .contains("M7")
                .contains("G2")
                .doesNotContain("gemini-2.0-flash")
                .doesNotContain("pending a paid plan")
                .doesNotContain("`orderId`, `customerId`")
                .doesNotContain("`totalAmount`");

        List<String> undocumentedEnvVars = envEntries.keySet().stream()
                .filter(key -> !readme.contains("`" + key + "`"))
                .toList();
        assertThat(undocumentedEnvVars)
                .as("Environment variables in .env.example missing from README.md")
                .isEmpty();

        assertThat(architecture)
                .contains("```mermaid")
                .contains("flowchart LR")
                .contains("V1__create_identity_schema.sql")
                .contains("V10__add_dispatch_recovery_index.sql")
                .contains("EtaCalculator")
                .contains("25.0 km/h")
                .contains("OrderTrackingBroadcaster")
                .contains("DispatchService")
                .contains("SupportService")
                .contains("GeminiSupportClient")
                .contains("gemini-3.5-flash-lite")
                .contains("order → offer → rider")
                .doesNotContain("gemini-2.0-flash")
                .doesNotContain("pending a paid plan");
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
