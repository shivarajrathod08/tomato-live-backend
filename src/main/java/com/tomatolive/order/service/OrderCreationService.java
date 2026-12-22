package com.tomatolive.order.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.customer.repository.CustomerRepository;
import com.tomatolive.order.dto.CreateOrderItemRequest;
import com.tomatolive.order.dto.CreateOrderRequest;
import com.tomatolive.order.dto.OrderItemResponse;
import com.tomatolive.order.dto.OrderResponse;
import com.tomatolive.order.repository.ExistingOrderSnapshot;
import com.tomatolive.order.repository.MenuItem;
import com.tomatolive.order.repository.MenuItemRepository;
import com.tomatolive.order.repository.OrderItemRecord;
import com.tomatolive.order.repository.OrderRecord;
import com.tomatolive.order.repository.OrderRepository;
import com.tomatolive.shared.exception.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderCreationService {

    private static final String INITIAL_ORDER_STATUS = "PLACED";
    private static final String INITIAL_PAYMENT_STATUS = "PENDING";
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 255;

    private final CustomerRepository customerRepository;
    private final MenuItemRepository menuItemRepository;
    private final OrderRepository orderRepository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public OrderCreationService(
            CustomerRepository customerRepository,
            MenuItemRepository menuItemRepository,
            OrderRepository orderRepository,
            ObjectMapper objectMapper,
            Clock clock) {
        this.customerRepository = customerRepository;
        this.menuItemRepository = menuItemRepository;
        this.orderRepository = orderRepository;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public OrderResponse createOrder(
            AuthenticatedPrincipal principal,
            String rawIdempotencyKey,
            CreateOrderRequest request) {
        String idempotencyKey = validateIdempotencyKey(rawIdempotencyKey);
        validateNoDuplicateMenuItems(request.items());

        UUID customerId = customerRepository.findIdByUserId(principal.userId())
                .orElseThrow(() -> new ApiException(
                        HttpStatus.FORBIDDEN,
                        "FORBIDDEN",
                        "Access denied."));

        String fingerprint = computeRequestFingerprint(request);

        Optional<ExistingOrderSnapshot> existing =
                orderRepository.findByCustomerAndIdempotencyKey(customerId, idempotencyKey);
        if (existing.isPresent()) {
            return resolveExistingOrder(existing.get(), fingerprint);
        }

        List<UUID> itemIds = request.items().stream()
                .map(CreateOrderItemRequest::menuItemId)
                .toList();
        Map<UUID, MenuItem> catalog = menuItemRepository.findByIds(itemIds).stream()
                .collect(Collectors.toMap(MenuItem::id, Function.identity()));

        UUID orderId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(clock);

        BigDecimal totalAmount = BigDecimal.ZERO.setScale(2, RoundingMode.UNNECESSARY);
        List<OrderItemResponse> itemResponses = new ArrayList<>();
        List<OrderItemRecord> itemRecords = new ArrayList<>();

        for (CreateOrderItemRequest requestedItem : request.items()) {
            MenuItem menuItem = catalog.get(requestedItem.menuItemId());
            if (menuItem == null || !menuItem.restaurantId().equals(request.restaurantId())) {
                throw new ApiException(
                        HttpStatus.NOT_FOUND,
                        "MENU_ITEM_NOT_FOUND",
                        "Menu item not found.");
            }
            if (!menuItem.available()) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "MENU_ITEM_UNAVAILABLE",
                        "Menu item is unavailable.");
            }
            BigDecimal unitPrice = menuItem.price().setScale(2, RoundingMode.UNNECESSARY);
            BigDecimal lineTotal = unitPrice.multiply(BigDecimal.valueOf(requestedItem.quantity()))
                    .setScale(2, RoundingMode.UNNECESSARY);
            totalAmount = totalAmount.add(lineTotal);

            itemResponses.add(new OrderItemResponse(
                    menuItem.name(),
                    requestedItem.quantity(),
                    unitPrice,
                    lineTotal));
            itemRecords.add(new OrderItemRecord(
                    UUID.randomUUID(),
                    orderId,
                    menuItem.name(),
                    requestedItem.quantity(),
                    unitPrice,
                    lineTotal));
        }

        OrderResponse response = new OrderResponse(
                orderId,
                customerId,
                request.restaurantId(),
                INITIAL_ORDER_STATUS,
                INITIAL_PAYMENT_STATUS,
                totalAmount,
                request.deliveryLatitude(),
                request.deliveryLongitude(),
                List.copyOf(itemResponses),
                now.toInstant());

        String responseSnapshot = serializeResponse(response);
        OrderRecord orderRecord = new OrderRecord(
                orderId,
                customerId,
                request.restaurantId(),
                INITIAL_ORDER_STATUS,
                INITIAL_PAYMENT_STATUS,
                totalAmount,
                request.deliveryLatitude(),
                request.deliveryLongitude(),
                idempotencyKey,
                fingerprint,
                responseSnapshot,
                now,
                now);

        if (!orderRepository.insertIfAbsent(orderRecord)) {
            ExistingOrderSnapshot winner = orderRepository
                    .findByCustomerAndIdempotencyKey(customerId, idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("Concurrent order snapshot not found."));
            return resolveExistingOrder(winner, fingerprint);
        }

        for (OrderItemRecord itemRecord : itemRecords) {
            orderRepository.insertItem(itemRecord);
        }
        orderRepository.insertInitialStatusHistory(UUID.randomUUID(), orderId, principal.userId(), now);

        return response;
    }

    private String validateIdempotencyKey(String rawIdempotencyKey) {
        if (rawIdempotencyKey == null) {
            throw validationError();
        }
        String trimmed = rawIdempotencyKey.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw validationError();
        }
        return trimmed;
    }

    private void validateNoDuplicateMenuItems(List<CreateOrderItemRequest> items) {
        Set<UUID> seen = new HashSet<>();
        for (CreateOrderItemRequest item : items) {
            if (!seen.add(item.menuItemId())) {
                throw validationError();
            }
        }
    }

    private OrderResponse resolveExistingOrder(ExistingOrderSnapshot existing, String fingerprint) {
        if (!existing.requestFingerprint().equals(fingerprint)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "IDEMPOTENCY_KEY_CONFLICT",
                    "Idempotency-Key was already used with a different request.");
        }
        return deserializeResponse(existing.responseSnapshot());
    }

    private String computeRequestFingerprint(CreateOrderRequest request) {
        StringBuilder canonical = new StringBuilder();
        canonical.append(request.restaurantId())
                .append('|')
                .append(normalizeCoordinate(request.deliveryLatitude()))
                .append('|')
                .append(normalizeCoordinate(request.deliveryLongitude()));

        List<CreateOrderItemRequest> sortedItems = request.items().stream()
                .sorted(Comparator.comparing(item -> item.menuItemId().toString()))
                .toList();
        for (CreateOrderItemRequest item : sortedItems) {
            canonical.append('|')
                    .append(item.menuItemId())
                    .append(':')
                    .append(item.quantity());
        }

        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable.");
        }
    }

    private String normalizeCoordinate(Double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    private String serializeResponse(OrderResponse response) {
        try {
            return objectMapper.writeValueAsString(response);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize order response.");
        }
    }

    private OrderResponse deserializeResponse(String snapshot) {
        try {
            return objectMapper.readValue(snapshot, OrderResponse.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to deserialize order response snapshot.");
        }
    }

    private ApiException validationError() {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "VALIDATION_ERROR",
                "Request validation failed.");
    }
}
