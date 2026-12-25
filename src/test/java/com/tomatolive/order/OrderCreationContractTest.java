package com.tomatolive.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.tomatolive.customer.repository.CustomerRepository;
import com.tomatolive.order.repository.ExistingOrderSnapshot;
import com.tomatolive.order.repository.MenuItem;
import com.tomatolive.order.repository.MenuItemRepository;
import com.tomatolive.order.repository.OrderRecord;
import com.tomatolive.order.repository.OrderRepository;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tomato.security.jwt-secret=" + OrderCreationContractTest.TEST_JWT_SECRET,
                "tomato.security.jwt-expiration-seconds=3600",
                "tomato.payment.webhook-secret=test-only-webhook-secret-value",
                "tomato.payment.webhook-tolerance-seconds=300",
                "tomato.redis.host=localhost",
                "tomato.redis.port=6379",
                "tomato.redis.database=0",
                "tomato.redis.timeout-seconds=5",
                "tomato.database.url=jdbc:postgresql://localhost:5432/tomatolive",
                "tomato.database.username=test-db-user",
                "tomato.database.password=test-only-db-password",
                "management.health.db.enabled=false",
                "spring.flyway.enabled=false"
        })
@Import(OrderCreationContractTest.FixedClockConfiguration.class)
class OrderCreationContractTest {

    static final String TEST_JWT_SECRET = "test-only-jwt-secret-value-at-least-32-bytes";
    private static final Instant FIXED_INSTANT = Instant.parse("2026-12-22T12:00:00Z");
    private static final String ORDERS_PATH = "/api/orders";
    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    static final UUID RESTAURANT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    static final UUID PIZZA_ITEM_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    static final UUID DRINK_ITEM_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    static final UUID UNAVAILABLE_ITEM_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");
    static final UUID UNKNOWN_ITEM_ID = UUID.fromString("55555555-5555-5555-5555-555555555555");

    @TestConfiguration
    static class FixedClockConfiguration {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);
        }
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private CustomerRepository customerRepository;

    @MockitoBean
    private MenuItemRepository menuItemRepository;

    @MockitoBean
    private OrderRepository orderRepository;

    @MockitoBean
    private PlatformTransactionManager transactionManager;

    private final Map<String, ExistingOrderSnapshot> storedOrders = new ConcurrentHashMap<>();
    private final Map<UUID, MenuItem> catalogItems = Map.of(
            PIZZA_ITEM_ID, new MenuItem(PIZZA_ITEM_ID, RESTAURANT_ID, "Margherita Pizza", new BigDecimal("199.50"), true),
            DRINK_ITEM_ID, new MenuItem(DRINK_ITEM_ID, RESTAURANT_ID, "Masala Lemonade", new BigDecimal("49.25"), true),
            UNAVAILABLE_ITEM_ID, new MenuItem(UNAVAILABLE_ITEM_ID, RESTAURANT_ID, "Seasonal Soup", new BigDecimal("99.00"), false));

    @BeforeEach
    void setUpRepositories() {
        storedOrders.clear();
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(invocation -> new SimpleTransactionStatus());
        when(customerRepository.findIdByUserId(any(UUID.class))).thenAnswer(invocation -> {
            UUID userId = invocation.getArgument(0);
            return Optional.of(UUID.nameUUIDFromBytes(userId.toString().getBytes(StandardCharsets.UTF_8)));
        });
        when(menuItemRepository.findByIds(anyList())).thenAnswer(invocation -> {
            List<UUID> ids = invocation.getArgument(0);
            return ids.stream().map(catalogItems::get).filter(Objects::nonNull).toList();
        });
        when(orderRepository.findByCustomerAndIdempotencyKey(any(UUID.class), anyString()))
                .thenAnswer(invocation -> {
                    UUID customerId = invocation.getArgument(0);
                    String key = invocation.getArgument(1);
                    return Optional.ofNullable(storedOrders.get(customerId + ":" + key));
                });
        when(orderRepository.insertIfAbsent(any(OrderRecord.class))).thenAnswer(invocation -> {
            OrderRecord record = invocation.getArgument(0);
            ExistingOrderSnapshot snapshot = new ExistingOrderSnapshot(
                    record.id(), record.requestFingerprint(), record.responseSnapshot());
            return storedOrders.putIfAbsent(record.customerId() + ":" + record.idempotencyKey(), snapshot) == null;
        });
    }

    @Test
    void createsOrderForAuthenticatedCustomerWithServerSidePricingAndSnapshots() throws Exception {
        String token = signJwt(UUID.randomUUID(), "CUSTOMER");
        String idempotencyKey = "order-key-1";

        ResponseEntity<String> response = postOrder(token, idempotencyKey, validOrderPayload());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(UUID.fromString(json.get("id").asText())).isNotNull();
        assertThat(json.has("orderId")).isFalse();
        assertThat(UUID.fromString(json.get("customerId").asText())).isNotNull();
        assertThat(json.get("restaurantId").asText()).isEqualTo(RESTAURANT_ID.toString());
        assertThat(json.get("status").asText()).isEqualTo("PLACED");
        assertThat(json.get("paymentStatus").asText()).isEqualTo("PENDING");
        assertThat(new BigDecimal(json.get("total").asText()))
                .isEqualByComparingTo("448.25");
        assertThat(json.has("totalAmount")).isFalse();
        assertThat(json.get("deliveryLatitude").asDouble()).isEqualTo(17.385);
        assertThat(json.get("deliveryLongitude").asDouble()).isEqualTo(78.4867);
        assertThat(Instant.parse(json.get("createdAt").asText())).isEqualTo(FIXED_INSTANT);

        JsonNode items = json.get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("itemName").asText()).isEqualTo("Margherita Pizza");
        assertThat(items.get(0).get("quantity").asInt()).isEqualTo(2);
        assertThat(new BigDecimal(items.get(0).get("unitPrice").asText()))
                .isEqualByComparingTo("199.50");
        assertThat(new BigDecimal(items.get(0).get("lineTotal").asText()))
                .isEqualByComparingTo("399.00");
        assertThat(items.get(1).get("itemName").asText()).isEqualTo("Masala Lemonade");
        assertThat(items.get(1).get("quantity").asInt()).isEqualTo(1);
        assertThat(new BigDecimal(items.get(1).get("unitPrice").asText()))
                .isEqualByComparingTo("49.25");
        assertThat(new BigDecimal(items.get(1).get("lineTotal").asText()))
                .isEqualByComparingTo("49.25");
    }

    @Test
    void rejectsUnauthenticatedOrderCreationWithStandardizedUnauthorized() throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(IDEMPOTENCY_KEY_HEADER, "anon-key");

        ResponseEntity<String> response = restTemplate.exchange(
                ORDERS_PATH,
                HttpMethod.POST,
                new HttpEntity<>(validOrderPayload(), headers),
                String.class);

        assertStandardError(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESTAURANT", "RIDER", "ADMIN"})
    void forbidsNonCustomerRolesFromCreatingOrders(String role) throws Exception {
        String token = signJwt(UUID.randomUUID(), role);

        ResponseEntity<String> response = postOrder(token, "role-key-" + role, validOrderPayload());

        assertStandardError(response, HttpStatus.FORBIDDEN, "FORBIDDEN");
    }

    @Test
    void ignoresSpoofedCustomerIdPricesTotalsAndStatuses() throws Exception {
        UUID realCustomerUserId = UUID.randomUUID();
        UUID spoofedCustomerId = UUID.randomUUID();
        String token = signJwt(realCustomerUserId, "CUSTOMER");
        String payload = """
                {
                  "customerId": "%s",
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "status": "DELIVERED",
                  "paymentStatus": "SUCCEEDED",
                  "totalAmount": 0.01,
                  "items": [
                    {
                      "menuItemId": "%s",
                      "quantity": 2,
                      "unitPrice": 0.01,
                      "price": 0.01,
                      "itemName": "Spoofed Item"
                    },
                    {
                      "menuItemId": "%s",
                      "quantity": 1,
                      "unitPrice": 0.00
                    }
                  ]
                }
                """.formatted(spoofedCustomerId, RESTAURANT_ID, PIZZA_ITEM_ID, DRINK_ITEM_ID);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        headers.set(IDEMPOTENCY_KEY_HEADER, "spoof-key");
        headers.set("X-Role", "ADMIN");
        headers.set("X-User-Id", spoofedCustomerId.toString());

        ResponseEntity<String> response = restTemplate.exchange(
                ORDERS_PATH,
                HttpMethod.POST,
                new HttpEntity<>(payload, headers),
                String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("customerId").asText()).isNotEqualTo(spoofedCustomerId.toString());
        assertThat(json.get("status").asText()).isEqualTo("PLACED");
        assertThat(json.get("paymentStatus").asText()).isEqualTo("PENDING");
        assertThat(new BigDecimal(json.get("total").asText()))
                .isEqualByComparingTo("448.25");
        assertThat(json.has("totalAmount")).isFalse();
        assertThat(json.get("items").get(0).get("itemName").asText()).isEqualTo("Margherita Pizza");
    }

    @Test
    void rejectsMissingAndBlankIdempotencyKeyHeader() throws Exception {
        String token = signJwt(UUID.randomUUID(), "CUSTOMER");

        assertStandardError(postOrder(token, null, validOrderPayload()), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
        assertStandardError(postOrder(token, "", validOrderPayload()), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
        assertStandardError(postOrder(token, "   ", validOrderPayload()), HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
    }

    @Test
    void rejectsMissingRestaurantIdAndEmptyItems() throws Exception {
        String token = signJwt(UUID.randomUUID(), "CUSTOMER");
        String missingRestaurantPayload = """
                {
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": [
                    { "menuItemId": "%s", "quantity": 1 }
                  ]
                }
                """.formatted(PIZZA_ITEM_ID);
        String emptyItemsPayload = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": []
                }
                """.formatted(RESTAURANT_ID);

        assertStandardError(
                postOrder(token, "missing-restaurant", missingRestaurantPayload),
                HttpStatus.BAD_REQUEST,
                "VALIDATION_ERROR");
        assertStandardError(
                postOrder(token, "empty-items", emptyItemsPayload),
                HttpStatus.BAD_REQUEST,
                "VALIDATION_ERROR");
    }

    @Test
    void rejectsUnknownMenuItem() throws Exception {
        String token = signJwt(UUID.randomUUID(), "CUSTOMER");
        String payload = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": [
                    { "menuItemId": "%s", "quantity": 1 }
                  ]
                }
                """.formatted(RESTAURANT_ID, UNKNOWN_ITEM_ID);

        assertStandardError(
                postOrder(token, "unknown-item", payload),
                HttpStatus.NOT_FOUND,
                "MENU_ITEM_NOT_FOUND");
    }

    @Test
    void rejectsUnavailableMenuItem() throws Exception {
        String token = signJwt(UUID.randomUUID(), "CUSTOMER");
        String payload = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": [
                    { "menuItemId": "%s", "quantity": 1 }
                  ]
                }
                """.formatted(RESTAURANT_ID, UNAVAILABLE_ITEM_ID);

        assertStandardError(
                postOrder(token, "unavailable-item", payload),
                HttpStatus.CONFLICT,
                "MENU_ITEM_UNAVAILABLE");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void rejectsNonPositiveItemQuantities(int quantity) throws Exception {
        String token = signJwt(UUID.randomUUID(), "CUSTOMER");
        String payload = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": [
                    { "menuItemId": "%s", "quantity": %d }
                  ]
                }
                """.formatted(RESTAURANT_ID, PIZZA_ITEM_ID, quantity);

        assertStandardError(
                postOrder(token, "bad-qty-" + quantity, payload),
                HttpStatus.BAD_REQUEST,
                "VALIDATION_ERROR");
    }

    @Test
    void enforcesMaximumOrderItemQuantityBeforePersistence() throws Exception {
        String token = signJwt(UUID.randomUUID(), "CUSTOMER");
        String maxAllowedPayload = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": [
                    { "menuItemId": "%s", "quantity": 100 }
                  ]
                }
                """.formatted(RESTAURANT_ID, PIZZA_ITEM_ID);
        String aboveMaxPayload = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": [
                    { "menuItemId": "%s", "quantity": 101 }
                  ]
                }
                """.formatted(RESTAURANT_ID, PIZZA_ITEM_ID);

        assertStandardError(
                postOrder(token, "above-max-qty", aboveMaxPayload),
                HttpStatus.BAD_REQUEST,
                "VALIDATION_ERROR");
        verify(orderRepository, never()).insertIfAbsent(any());

        ResponseEntity<String> allowed = postOrder(token, "max-qty", maxAllowedPayload);
        assertThat(allowed.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void enforcesMaximumOrderItemCountBeforePersistence() throws Exception {
        String token = signJwt(UUID.randomUUID(), "CUSTOMER");
        List<MenuItem> generatedMenu = IntStream.range(0, 51)
                .mapToObj(index -> new MenuItem(
                        UUID.randomUUID(),
                        RESTAURANT_ID,
                        "Item " + index,
                        new BigDecimal("10.00"),
                        true))
                .toList();
        when(menuItemRepository.findByIds(anyList())).thenAnswer(invocation -> {
            List<UUID> ids = invocation.getArgument(0);
            return generatedMenu.stream().filter(item -> ids.contains(item.id())).toList();
        });

        String fiftyOneItemsPayload = orderPayloadWithItems(generatedMenu);
        assertStandardError(
                postOrder(token, "above-max-items", fiftyOneItemsPayload),
                HttpStatus.BAD_REQUEST,
                "VALIDATION_ERROR");
        verify(orderRepository, never()).insertIfAbsent(any());

        String fiftyItemsPayload = orderPayloadWithItems(generatedMenu.subList(0, 50));
        ResponseEntity<String> allowed = postOrder(token, "max-items", fiftyItemsPayload);
        assertThat(allowed.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    private String orderPayloadWithItems(List<MenuItem> menuItems) {
        String itemsJson = menuItems.stream()
                .map(item -> "{\"menuItemId\":\"%s\",\"quantity\":1}".formatted(item.id()))
                .collect(Collectors.joining(","));
        return """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": [%s]
                }
                """.formatted(RESTAURANT_ID, itemsJson);
    }

    @ParameterizedTest
    @CsvSource({
            "90.1, 78.4867",
            "-90.1, 78.4867",
            "17.385, 180.1",
            "17.385, -180.1"
    })
    void rejectsInvalidDeliveryCoordinates(double latitude, double longitude) throws Exception {
        String token = signJwt(UUID.randomUUID(), "CUSTOMER");
        String payload = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": %s,
                  "deliveryLongitude": %s,
                  "items": [
                    { "menuItemId": "%s", "quantity": 1 }
                  ]
                }
                """.formatted(RESTAURANT_ID, latitude, longitude, PIZZA_ITEM_ID);

        assertStandardError(
                postOrder(token, "bad-coords-" + latitude + "-" + longitude, payload),
                HttpStatus.BAD_REQUEST,
                "VALIDATION_ERROR");
    }

    @Test
    void rejectsMalformedJsonRequestBody() throws Exception {
        String token = signJwt(UUID.randomUUID(), "CUSTOMER");

        assertStandardError(
                postOrder(token, "malformed-json", "{invalid-json"),
                HttpStatus.BAD_REQUEST,
                "VALIDATION_ERROR");
    }

    @Test
    void replaysOriginalResponseSnapshotForSemanticallyIdenticalIdempotentRequest() throws Exception {
        String token = signJwt(UUID.randomUUID(), "CUSTOMER");
        String key = "replay-key";
        String reorderedPayload = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": [
                    { "menuItemId": "%s", "quantity": 1 },
                    { "menuItemId": "%s", "quantity": 2 }
                  ]
                }
                """.formatted(RESTAURANT_ID, DRINK_ITEM_ID, PIZZA_ITEM_ID);

        ResponseEntity<String> first = postOrder(token, key, validOrderPayload());
        ResponseEntity<String> replay = postOrder(token, key, reorderedPayload);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(objectMapper.readTree(replay.getBody()))
                .isEqualTo(objectMapper.readTree(first.getBody()));
    }

    @Test
    void rejectsReusedIdempotencyKeyWithDifferentRequestPayload() throws Exception {
        String token = signJwt(UUID.randomUUID(), "CUSTOMER");
        String key = "conflict-key";
        String differentPayload = """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": [
                    { "menuItemId": "%s", "quantity": 3 }
                  ]
                }
                """.formatted(RESTAURANT_ID, PIZZA_ITEM_ID);

        ResponseEntity<String> first = postOrder(token, key, validOrderPayload());
        ResponseEntity<String> conflict = postOrder(token, key, differentPayload);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertStandardError(conflict, HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT");
    }

    @Test
    void scopesIdempotencyKeysIndependentlyPerCustomer() throws Exception {
        String customerOneToken = signJwt(UUID.randomUUID(), "CUSTOMER");
        String customerTwoToken = signJwt(UUID.randomUUID(), "CUSTOMER");
        String sharedKey = "shared-customer-key";

        ResponseEntity<String> first = postOrder(customerOneToken, sharedKey, validOrderPayload());
        ResponseEntity<String> second = postOrder(customerTwoToken, sharedKey, validOrderPayload());

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode firstJson = objectMapper.readTree(first.getBody());
        JsonNode secondJson = objectMapper.readTree(second.getBody());
        assertThat(secondJson.get("id").asText()).isNotEqualTo(firstJson.get("id").asText());
        assertThat(secondJson.get("customerId").asText()).isNotEqualTo(firstJson.get("customerId").asText());
    }

    private String validOrderPayload() {
        return """
                {
                  "restaurantId": "%s",
                  "deliveryLatitude": 17.385,
                  "deliveryLongitude": 78.4867,
                  "items": [
                    { "menuItemId": "%s", "quantity": 2 },
                    { "menuItemId": "%s", "quantity": 1 }
                  ]
                }
                """.formatted(RESTAURANT_ID, PIZZA_ITEM_ID, DRINK_ITEM_ID);
    }

    private ResponseEntity<String> postOrder(String token, String idempotencyKey, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        if (idempotencyKey != null) {
            headers.set(IDEMPOTENCY_KEY_HEADER, idempotencyKey);
        }
        return restTemplate.exchange(
                ORDERS_PATH,
                HttpMethod.POST,
                new HttpEntity<>(jsonBody, headers),
                String.class);
    }

    private void assertStandardError(
            ResponseEntity<String> response,
            HttpStatus expectedStatus,
            String expectedCode) throws Exception {
        assertThat(response.getStatusCode()).isEqualTo(expectedStatus);
        assertThat(response.getHeaders().getContentType()).isNotNull();
        assertThat(response.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        JsonNode json = objectMapper.readTree(response.getBody());
        assertThat(json.get("status").asInt()).isEqualTo(expectedStatus.value());
        assertThat(json.get("error").asText()).isEqualTo(expectedStatus.name());
        assertThat(json.get("code").asText()).isEqualTo(expectedCode);
        assertThat(json.get("path").asText()).isEqualTo(ORDERS_PATH);
        assertThat(response.getBody()).doesNotContain(TEST_JWT_SECRET);
    }

    private String signJwt(UUID userId, String role) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(userId.toString())
                .claim("role", role)
                .issueTime(Date.from(FIXED_INSTANT.minusSeconds(10)))
                .expirationTime(Date.from(FIXED_INSTANT.plusSeconds(3590)))
                .build();
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.HS256)
                .type(JOSEObjectType.JWT)
                .build();
        SignedJWT signedJwt = new SignedJWT(header, claims);
        signedJwt.sign(new MACSigner(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8)));
        return signedJwt.serialize();
    }
}
