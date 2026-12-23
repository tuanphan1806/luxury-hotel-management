package com.hotel.backend.service.Impl;

import com.hotel.backend.constant.TokenType;
import com.hotel.backend.exception.ExpiredSessionTokenException;
import com.hotel.backend.exception.InvalidDataException;
import com.hotel.backend.service.JwtService;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;

@Service
public class JwtServiceImpl implements JwtService {
    @Value("${jwt.expiryMinutes}")
    private long expiryMinutes;
    @Value("${jwt.expiryDay}")
    private long expiryDay;

    @Value("${jwt.accessKey}")
    private String accessKey;

    @Value("${jwt.refreshKey}")
    private String refreshKey;

    private byte[] accessBytes;
    private byte[] refreshBytes;

    @PostConstruct
    void validateSigningKeys() {
        accessBytes = decodeAndValidateKey(accessKey, "JWT_ACCESS_KEY");
        refreshBytes = decodeAndValidateKey(refreshKey, "JWT_REFRESH_KEY");
        if (Arrays.equals(accessBytes, refreshBytes)) {
            throw new IllegalStateException("JWT access key và refresh key phải khác nhau");
        }
    }

    private byte[] decodeAndValidateKey(String encodedKey, String propertyName) {
        if (encodedKey == null || encodedKey.isBlank()) {
            throw new IllegalStateException(propertyName + " chưa được cấu hình");
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(encodedKey.trim());
            if (decoded.length < 32) {
                throw new IllegalStateException(propertyName + " phải có ít nhất 256 bit");
            }
            return decoded;
        } catch (IllegalStateException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new IllegalStateException(propertyName + " phải là chuỗi Base64 hợp lệ", exception);
        }
    }

    @Override
    public String generateAccessToken(String username, List<String> authorities, long securityVersion) {
        return issue(TokenType.ACCESS_TOKEN, username, authorities, securityVersion, Duration.ofMinutes(expiryMinutes));
    }

    @Override
    public String generateRefreshToken(String username, List<String> authorities, long securityVersion) {
        return issue(TokenType.REFRESH_TOKEN, username, authorities, securityVersion, Duration.ofDays(expiryDay));
    }

    // Match the previous issuer's key-size selection so active sessions survive upgrades and rollbacks.
    private static JWSAlgorithm algorithm(byte[] key) {
        if (key.length >= 64) return JWSAlgorithm.HS512;
        if (key.length >= 48) return JWSAlgorithm.HS384;
        return JWSAlgorithm.HS256;
    }

    private byte[] signingKey(TokenType type) {
        return switch (type) {
            case ACCESS_TOKEN -> accessBytes;
            case REFRESH_TOKEN -> refreshBytes;
        };
    }

    private static String purpose(TokenType type) {
        return type == TokenType.ACCESS_TOKEN ? "access" : "refresh";
    }

    private String issue(TokenType type, String username, List<String> authorities, long version, Duration ttl) {
        Instant now = Instant.now();
        byte[] key = signingKey(type);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .jwtID(UUID.randomUUID().toString())
                .subject(username)
                .claim("role", authorities)
                .claim("ver", version)
                .claim("typ", purpose(type))
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(ttl)))
                .build();
        SignedJWT token = new SignedJWT(new JWSHeader(algorithm(key)), claims);
        try {
            token.sign(new MACSigner(key));
            return token.serialize();
        } catch (JOSEException exception) {
            throw new IllegalStateException("Cannot sign session token", exception);
        }
    }

    private static InvalidDataException invalidToken() {
        return new InvalidDataException("Token không còn hợp lệ");
    }

    private JWTClaimsSet verifiedClaims(String token, TokenType type) {
        if (token == null || token.isBlank()) throw invalidToken();
        byte[] key = signingKey(type);
        try {
            // Only compact, uncompressed signed sessions. No JWE or header-selected keys.
            SignedJWT jwt = SignedJWT.parse(token);
            JWSHeader header = jwt.getHeader();
            if (!algorithm(key).equals(header.getAlgorithm()) || !header.isBase64URLEncodePayload()
                    || header.getCustomParams().containsKey("zip") || !jwt.verify(new MACVerifier(key))) {
                throw invalidToken();
            }
            JWTClaimsSet claims = jwt.getJWTClaimsSet();
            Date now = new Date();
            if (!purpose(type).equals(claims.getStringClaim("typ"))
                    || claims.getSubject() == null || claims.getSubject().isBlank()
                    || claims.getJWTID() == null || claims.getJWTID().isBlank()
                    || claims.getLongClaim("ver") == null || claims.getExpirationTime() == null
                    || (claims.getNotBeforeTime() != null && claims.getNotBeforeTime().after(now))) {
                throw invalidToken();
            }
            if (!claims.getExpirationTime().after(now)) throw new ExpiredSessionTokenException();
            return claims;
        } catch (ParseException | JOSEException | IllegalArgumentException exception) {
            throw invalidToken();
        }
    }

    @Override
    public String extractUsername(String token, TokenType type) {
        return verifiedClaims(token, type).getSubject();
    }

    @Override
    public String extractJti(String token, TokenType type) {
        return verifiedClaims(token, type).getJWTID();
    }

    @Override
    public Date extractExpiration(String token, TokenType type) {
        return verifiedClaims(token, type).getExpirationTime();
    }

    @Override
    public long extractSecurityVersion(String token, TokenType type) {
        return ((Number) verifiedClaims(token, type).getClaim("ver")).longValue();
    }
}
