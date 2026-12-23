package com.hotel.backend.service;

import com.hotel.backend.constant.TokenType;
import com.hotel.backend.exception.ExpiredSessionTokenException;
import com.hotel.backend.exception.InvalidDataException;
import com.hotel.backend.service.Impl.JwtServiceImpl;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceImplTest {
    private JwtServiceImpl jwtService;

    @BeforeEach
    void setUp() {
        jwtService = new JwtServiceImpl();
        ReflectionTestUtils.setField(jwtService, "expiryMinutes", 5L);
        ReflectionTestUtils.setField(jwtService, "expiryDay", 7L);
        ReflectionTestUtils.setField(jwtService, "accessKey", key("access-key-for-tests-32-bytes!!!"));
        ReflectionTestUtils.setField(jwtService, "refreshKey", key("refresh-key-for-tests-32-bytes!!"));
        ReflectionTestUtils.invokeMethod(jwtService, "validateSigningKeys");
    }

    @Test
    void tokenCarriesSecurityVersionAndSubject() {
        String token = jwtService.generateAccessToken("security-user", List.of("ROLE_CUSTOMER"), 7L);

        assertThat(jwtService.extractUsername(token, TokenType.ACCESS_TOKEN)).isEqualTo("security-user");
        assertThat(jwtService.extractSecurityVersion(token, TokenType.ACCESS_TOKEN)).isEqualTo(7L);
        assertThat(jwtService.extractJti(token, TokenType.ACCESS_TOKEN)).isNotBlank();
    }

    @Test
    void accessTokenCannotBeVerifiedWithRefreshKey() {
        String token = jwtService.generateAccessToken("security-user", List.of("ROLE_CUSTOMER"), 0L);

        assertThatThrownBy(() -> jwtService.extractUsername(token, TokenType.REFRESH_TOKEN))
                .isInstanceOf(RuntimeException.class);
    }

    @ParameterizedTest
    @CsvSource({"32,HS256", "48,HS384", "64,HS512"})
    void sessionFormatAndKeySelectionStayCompatible(int keyBytes, String algorithm) throws Exception {
        ReflectionTestUtils.setField(jwtService, "refreshKey", key("r".repeat(keyBytes)));
        ReflectionTestUtils.invokeMethod(jwtService, "validateSigningKeys");
        String token = jwtService.generateRefreshToken("operator", List.of("ROLE_STAFF"), 9L);
        var signed = SignedJWT.parse(token);
        assertThat(signed.getHeader().getAlgorithm().getName()).isEqualTo(algorithm);
        var claims = signed.getJWTClaimsSet();
        assertThat(claims.getStringListClaim("role")).containsExactly("ROLE_STAFF");
        assertThat(claims.getStringClaim("typ")).isEqualTo("refresh");
        assertThat(claims.getExpirationTime().getTime() - claims.getIssueTime().getTime())
                .isEqualTo(java.time.Duration.ofDays(7).toMillis());
        assertThat(jwtService.extractSecurityVersion(token, TokenType.REFRESH_TOKEN)).isEqualTo(9L);
        assertThatThrownBy(() -> jwtService.extractUsername(token, TokenType.ACCESS_TOKEN))
                .isInstanceOf(InvalidDataException.class);
    }

    @Test
    void rejectUnsupportedSessionsEvenWithTheCorrectTestKey() throws Exception {
        var claims = SignedJWT.parse(jwtService.generateAccessToken("operator", List.of(), 1L)).getJWTClaimsSet();
        var normal = new JWSHeader(JWSAlgorithm.HS256);
        assertRejected(new SignedJWT(normal, new JWTClaimsSet.Builder(claims).claim("typ", "refresh").build()));
        assertRejected(new SignedJWT(normal, new JWTClaimsSet.Builder(claims).claim("ver", null).build()));
        assertRejected(new SignedJWT(normal, new JWTClaimsSet.Builder(claims).expirationTime(null).build()));
        assertRejected(new SignedJWT(normal, new JWTClaimsSet.Builder(claims)
                .notBeforeTime(new Date(System.currentTimeMillis() + 60_000)).build()));
        assertRejected(new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256)
                .customParam("zip", "DEF").build(), claims));
        assertThatThrownBy(() -> jwtService.extractUsername("invalid.session.value.extra.field", TokenType.ACCESS_TOKEN))
                .isInstanceOf(InvalidDataException.class);
    }

    private void assertRejected(SignedJWT jwt) throws Exception {
        jwt.sign(new MACSigner("access-key-for-tests-32-bytes!!!".getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> jwtService.extractUsername(jwt.serialize(), TokenType.ACCESS_TOKEN))
                .isExactlyInstanceOf(InvalidDataException.class);
    }

    @Test
    void onlyVerifiedExpiredTokensTriggerRefresh() {
        ReflectionTestUtils.setField(jwtService, "expiryMinutes", -1L);
        String token = jwtService.generateAccessToken("operator", List.of(), 1L);
        assertThatThrownBy(() -> jwtService.extractUsername(token, TokenType.ACCESS_TOKEN))
                .isExactlyInstanceOf(ExpiredSessionTokenException.class);
        int signature = token.lastIndexOf('.') + 1;
        String changed = token.substring(0, signature) + (token.charAt(signature) == 'A' ? 'B' : 'A')
                + token.substring(signature + 1);
        assertThatThrownBy(() -> jwtService.extractUsername(changed, TokenType.ACCESS_TOKEN))
                .isExactlyInstanceOf(InvalidDataException.class);
    }

    /** Ứng dụng phải fail-fast thay vì chỉ lỗi khi request đăng nhập đầu tiên chạy. */
    @Test
    void blankSigningKeyIsRejectedAtStartupValidation() {
        ReflectionTestUtils.setField(jwtService, "accessKey", " ");

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(jwtService, "validateSigningKeys"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_ACCESS_KEY");
    }

    /** Access token và refresh token phải dùng hai secret độc lập. */
    @Test
    void reusedSigningKeyIsRejectedAtStartupValidation() {
        String sharedKey = key("shared-signing-key-for-tests-at-least-32-bytes");
        ReflectionTestUtils.setField(jwtService, "accessKey", sharedKey);
        ReflectionTestUtils.setField(jwtService, "refreshKey", sharedKey);

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(jwtService, "validateSigningKeys"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("phải khác nhau");
    }

    private String key(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
