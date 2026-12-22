package com.tomatolive.auth.service;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.KeyLengthException;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.shared.config.SecurityProperties;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class JwtTokenService {

    private static final String ROLE_CLAIM = "role";
    private static final Set<String> SUPPORTED_ROLES = Set.of("CUSTOMER", "RESTAURANT", "RIDER", "ADMIN");

    private final JWSSigner signer;
    private final JWSVerifier verifier;
    private final long expirationSeconds;
    private final Clock clock;

    public JwtTokenService(SecurityProperties securityProperties, Clock clock) {
        byte[] secretBytes = securityProperties.jwtSecret().getBytes(StandardCharsets.UTF_8);
        this.signer = createSigner(secretBytes);
        this.verifier = createVerifier(secretBytes);
        this.expirationSeconds = securityProperties.jwtExpirationSeconds();
        this.clock = clock;
    }

    public String issueAccessToken(UUID userId, String role) {
        Instant issuedAt = Instant.now(clock);
        Instant expiresAt = issuedAt.plusSeconds(expirationSeconds);
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.HS256)
                .type(JOSEObjectType.JWT)
                .build();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(userId.toString())
                .claim(ROLE_CLAIM, role)
                .issueTime(Date.from(issuedAt))
                .expirationTime(Date.from(expiresAt))
                .build();
        SignedJWT signedJwt = new SignedJWT(header, claims);
        try {
            signedJwt.sign(signer);
        } catch (JOSEException exception) {
            throw new IllegalStateException("Failed to sign JWT token.");
        }
        return signedJwt.serialize();
    }

    public Optional<AuthenticatedPrincipal> verifyAccessToken(String token) {
        try {
            SignedJWT signedJwt = SignedJWT.parse(token);
            if (!JWSAlgorithm.HS256.equals(signedJwt.getHeader().getAlgorithm())) {
                return Optional.empty();
            }
            if (!signedJwt.verify(verifier)) {
                return Optional.empty();
            }
            JWTClaimsSet claims = signedJwt.getJWTClaimsSet();
            Date expirationTime = claims.getExpirationTime();
            if (expirationTime == null || !expirationTime.toInstant().isAfter(Instant.now(clock))) {
                return Optional.empty();
            }
            String subject = claims.getSubject();
            if (subject == null || subject.isBlank()) {
                return Optional.empty();
            }
            UUID userId = UUID.fromString(subject);
            Object rawRole = claims.getClaim(ROLE_CLAIM);
            if (!(rawRole instanceof String role) || !SUPPORTED_ROLES.contains(role)) {
                return Optional.empty();
            }
            return Optional.of(new AuthenticatedPrincipal(userId, role));
        } catch (ParseException | JOSEException | IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    public long expirationSeconds() {
        return expirationSeconds;
    }

    private JWSSigner createSigner(byte[] secretBytes) {
        try {
            return new MACSigner(secretBytes);
        } catch (KeyLengthException exception) {
            throw new IllegalStateException("JWT secret length is invalid for HS256 signing.");
        }
    }

    private JWSVerifier createVerifier(byte[] secretBytes) {
        try {
            return new MACVerifier(secretBytes);
        } catch (JOSEException exception) {
            throw new IllegalStateException("JWT secret length is invalid for HS256 verification.");
        }
    }
}
