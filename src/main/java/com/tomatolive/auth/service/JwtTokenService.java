package com.tomatolive.auth.service;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.KeyLengthException;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.tomatolive.shared.config.SecurityProperties;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class JwtTokenService {

    private static final String ROLE_CLAIM = "role";

    private final JWSSigner signer;
    private final long expirationSeconds;
    private final Clock clock;

    public JwtTokenService(SecurityProperties securityProperties, Clock clock) {
        this.signer = createSigner(securityProperties.jwtSecret());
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

    public long expirationSeconds() {
        return expirationSeconds;
    }

    private JWSSigner createSigner(String jwtSecret) {
        try {
            return new MACSigner(jwtSecret.getBytes(StandardCharsets.UTF_8));
        } catch (KeyLengthException exception) {
            throw new IllegalStateException("JWT secret length is invalid for HS256 signing.");
        }
    }
}
