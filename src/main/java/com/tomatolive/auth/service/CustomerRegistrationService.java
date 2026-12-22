package com.tomatolive.auth.service;

import com.tomatolive.auth.dto.RegisterCustomerRequest;
import com.tomatolive.auth.dto.RegisterCustomerResponse;
import com.tomatolive.auth.repository.UserRepository;
import com.tomatolive.customer.repository.CustomerRepository;
import com.tomatolive.shared.exception.ApiException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CustomerRegistrationService {

    private static final String CUSTOMER_ROLE = "CUSTOMER";
    private static final String UNIQUE_EMAIL_CONSTRAINT = "uq_users_email_lower";
    private static final String POSTGRES_UNIQUE_VIOLATION_SQL_STATE = "23505";
    private static final int MAX_BCRYPT_UTF8_BYTES = 72;

    private final UserRepository userRepository;
    private final CustomerRepository customerRepository;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;

    public CustomerRegistrationService(
            UserRepository userRepository,
            CustomerRepository customerRepository,
            PasswordEncoder passwordEncoder,
            Clock clock) {
        this.userRepository = userRepository;
        this.customerRepository = customerRepository;
        this.passwordEncoder = passwordEncoder;
        this.clock = clock;
    }

    @Transactional
    public RegisterCustomerResponse register(RegisterCustomerRequest request) {
        ensurePasswordWithinBcryptByteLimit(request.password());

        UUID userId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(clock);
        String passwordHash = passwordEncoder.encode(request.password());

        try {
            userRepository.insert(userId, request.email(), passwordHash, CUSTOMER_ROLE, now);
        } catch (DataIntegrityViolationException exception) {
            if (isDuplicateEmailViolation(exception)) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "EMAIL_ALREADY_EXISTS",
                        "An account with this email already exists.");
            }
            throw exception;
        }

        customerRepository.insert(customerId, userId, request.name(), now);

        return new RegisterCustomerResponse(
                userId,
                customerId,
                request.name(),
                request.email(),
                CUSTOMER_ROLE);
    }

    private void ensurePasswordWithinBcryptByteLimit(String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_UTF8_BYTES) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_ERROR",
                    "Request validation failed.");
        }
    }

    private boolean isDuplicateEmailViolation(DataIntegrityViolationException exception) {
        Throwable cause = exception.getMostSpecificCause();
        if (cause instanceof SQLException sqlException) {
            String message = sqlException.getMessage();
            return POSTGRES_UNIQUE_VIOLATION_SQL_STATE.equals(sqlException.getSQLState())
                    && message != null
                    && message.contains(UNIQUE_EMAIL_CONSTRAINT);
        }
        return false;
    }
}
