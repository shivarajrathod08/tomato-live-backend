package com.tomatolive.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomatolive.eval.dto.EvalActorsRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.Set;
import org.junit.jupiter.api.Test;

class EvalActorsRequestValidationTest {

    private final EvalActorsRequest.Location near = new EvalActorsRequest.Location(17.385, 78.4867);

    @Test
    void acceptsOneHundredRidersInSingleRequest() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();
            EvalActorsRequest request = new EvalActorsRequest(100, 1, 1, near, 2);
            Set<ConstraintViolation<EvalActorsRequest>> violations = validator.validate(request);
            assertThat(violations).isEmpty();
        }
    }

    @Test
    void rejectsRidersAboveOneHundredAndPreservesOtherLimits() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();
            assertThat(validator.validate(new EvalActorsRequest(101, 1, 1, near, 2))).isNotEmpty();
            assertThat(validator.validate(new EvalActorsRequest(1, 51, 1, near, 2))).isNotEmpty();
            assertThat(validator.validate(new EvalActorsRequest(1, 1, 51, near, 2))).isNotEmpty();
            assertThat(validator.validate(new EvalActorsRequest(1, 1, 1, near, 0))).isNotEmpty();
            assertThat(validator.validate(new EvalActorsRequest(1, 1, 1, near, 3))).isNotEmpty();
        }
    }
}
