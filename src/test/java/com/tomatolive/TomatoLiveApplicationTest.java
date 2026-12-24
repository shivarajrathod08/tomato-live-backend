package com.tomatolive;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomatolive.shared.config.PaymentProperties;
import com.tomatolive.shared.config.SecurityProperties;
import com.tomatolive.shared.exception.GlobalExceptionHandler;
import java.time.Clock;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=test-only-jwt-secret-value-at-least-32-bytes",
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.database.url=jdbc:postgresql://localhost:5432/tomatolive",
                "tomato.database.username=test-db-user",
                "tomato.database.password=test-only-db-password",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "management.health.db.enabled=false",
                "management.health.redis.enabled=false",
                "spring.flyway.enabled=false"
        })
class TomatoLiveApplicationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private Clock clock;

    @Autowired
    private GlobalExceptionHandler globalExceptionHandler;

    @Autowired
    private SecurityProperties securityProperties;

    @Autowired
    private PaymentProperties paymentProperties;

    @Test
    void startsApplicationAndExposesHealthyActuatorEndpoint() {
        ResponseEntity<String> response = restTemplate.getForEntity("/actuator/health", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo("{\"status\":\"UP\"}");
    }

    @Test
    void wiresUtcClockExceptionHandlerAndValidatedConfigurationBeans() {
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
        assertThat(globalExceptionHandler).isNotNull();
        assertThat(securityProperties.jwtExpirationSeconds()).isEqualTo(3600L);
        assertThat(paymentProperties.webhookToleranceSeconds()).isEqualTo(300L);
    }
}
