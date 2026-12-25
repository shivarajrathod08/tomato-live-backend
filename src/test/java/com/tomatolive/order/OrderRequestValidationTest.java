package com.tomatolive.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomatolive.order.dto.CreateOrderItemRequest;
import com.tomatolive.order.dto.CreateOrderRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OrderRequestValidationTest {

    private static ValidatorFactory validatorFactory;
    private static Validator validator;

    @BeforeAll
    static void setUpValidator() {
        validatorFactory = Validation.buildDefaultValidatorFactory();
        validator = validatorFactory.getValidator();
    }

    @AfterAll
    static void closeValidatorFactory() {
        validatorFactory.close();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 100})
    void acceptsOrderItemQuantityWithinBounds(int quantity) {
        CreateOrderItemRequest request = new CreateOrderItemRequest(UUID.randomUUID(), quantity);

        Set<ConstraintViolation<CreateOrderItemRequest>> violations = validator.validate(request);

        assertThat(violations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 101})
    void rejectsOrderItemQuantityOutsideBounds(int quantity) {
        CreateOrderItemRequest request = new CreateOrderItemRequest(UUID.randomUUID(), quantity);

        Set<ConstraintViolation<CreateOrderItemRequest>> violations = validator.validate(request);

        assertThat(violations).isNotEmpty();
        assertThat(violations).anyMatch(violation -> violation.getPropertyPath().toString().equals("quantity"));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 50})
    void acceptsOrderItemCountWithinBounds(int itemCount) {
        CreateOrderRequest request = buildOrderRequest(itemCount, 1);

        Set<ConstraintViolation<CreateOrderRequest>> violations = validator.validate(request);

        assertThat(violations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 51})
    void rejectsOrderItemCountOutsideBounds(int itemCount) {
        CreateOrderRequest request = buildOrderRequest(itemCount, 1);

        Set<ConstraintViolation<CreateOrderRequest>> violations = validator.validate(request);

        assertThat(violations).isNotEmpty();
        assertThat(violations).anyMatch(violation -> violation.getPropertyPath().toString().equals("items"));
    }

    @Test
    void validatesNestedItemQuantityInsideOrderRequest() {
        CreateOrderRequest request = buildOrderRequest(1, 101);

        Set<ConstraintViolation<CreateOrderRequest>> violations = validator.validate(request);

        assertThat(violations).isNotEmpty();
        assertThat(violations).anyMatch(violation -> violation.getPropertyPath().toString().equals("items[0].quantity"));
    }

    private CreateOrderRequest buildOrderRequest(int itemCount, int quantity) {
        List<CreateOrderItemRequest> items = IntStream.range(0, itemCount)
                .mapToObj(ignored -> new CreateOrderItemRequest(UUID.randomUUID(), quantity))
                .toList();
        return new CreateOrderRequest(UUID.randomUUID(), 17.385, 78.4867, items);
    }
}
