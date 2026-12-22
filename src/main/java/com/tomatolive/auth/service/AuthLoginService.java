package com.tomatolive.auth.service;

import com.tomatolive.auth.dto.LoginRequest;
import com.tomatolive.auth.dto.LoginResponse;
import com.tomatolive.auth.repository.UserCredentials;
import com.tomatolive.auth.repository.UserRepository;
import com.tomatolive.shared.exception.ApiException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AuthLoginService {

    private static final int MAX_BCRYPT_UTF8_BYTES = 72;
    private static final String BEARER_TOKEN_TYPE = "Bearer";
    private static final String INVALID_CREDENTIALS_CODE = "INVALID_CREDENTIALS";
    private static final String INVALID_CREDENTIALS_MESSAGE = "Invalid email or password.";
    private static final String DUMMY_PASSWORD_HASH =
            "$2a$10$K6YcZdg13T5qN67iH4vzPOhAUk.HiSHG3gJpVFWpvWvsfQf4hwHEu";

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService jwtTokenService;

    public AuthLoginService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            JwtTokenService jwtTokenService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenService = jwtTokenService;
    }

    public LoginResponse login(LoginRequest request) {
        if (request.password().getBytes(StandardCharsets.UTF_8).length > MAX_BCRYPT_UTF8_BYTES) {
            throw invalidCredentials();
        }

        Optional<UserCredentials> userOptional = userRepository.findByEmail(request.email());
        String passwordHashToVerify = userOptional
                .map(UserCredentials::passwordHash)
                .orElse(DUMMY_PASSWORD_HASH);
        boolean passwordMatches = passwordEncoder.matches(request.password(), passwordHashToVerify);

        if (userOptional.isEmpty() || !passwordMatches) {
            throw invalidCredentials();
        }

        UserCredentials user = userOptional.get();
        String accessToken = jwtTokenService.issueAccessToken(user.id(), user.role());
        return new LoginResponse(accessToken, BEARER_TOKEN_TYPE, jwtTokenService.expirationSeconds());
    }

    private ApiException invalidCredentials() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                INVALID_CREDENTIALS_CODE,
                INVALID_CREDENTIALS_MESSAGE);
    }
}
