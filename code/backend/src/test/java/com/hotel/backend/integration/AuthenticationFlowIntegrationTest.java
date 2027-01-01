package com.hotel.backend.integration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.backend.constant.UserStatus;
import com.hotel.backend.exception.GlobalExceptionHandler;
import com.hotel.backend.repository.UserRepository;
import com.hotel.backend.service.EmailService;
import com.hotel.backend.service.JwtService;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Base64;
import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthenticationFlowIntegrationTest {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired UserRepository userRepository;
    @Autowired JwtService jwtService;
    @Value("${jwt.refreshKey}") String refreshKey;

    @MockitoBean
    EmailService emailService;

    @Test
    void registerValidationRejectsInvalidEmailAndShortPasswordWithoutCreatingUser() throws Exception {
        String suffix = suffix();
        mockMvc.perform(post("/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "fullName": "QA Invalid",
                                  "username": "qa_invalid_%s",
                                  "email": "not-an-email",
                                  "phone": "09%s",
                                  "password": "123456"
                                }
                                """.formatted(suffix, suffix)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors").isArray());

        assertThat(userRepository.findByUsernameIgnoreCase("qa_invalid_" + suffix)).isEmpty();
    }

    @Test
    void registrationRejectsUsernameThatOnlyDiffersByLetterCase() throws Exception {
        String suffix = suffix();
        String username = "qa_unique_" + suffix;

        mockMvc.perform(post("/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "fullName": "QA First Identity",
                                  "username": "%s",
                                  "email": "first-%s@example.test",
                                  "phone": "071%s",
                                  "password": "QaPassword123!"
                                }
                                """.formatted(username, suffix, suffix)))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "fullName": "QA Duplicate Identity",
                                  "username": "%s",
                                  "email": "second-%s@example.test",
                                  "phone": "072%s",
                                  "password": "QaPassword123!"
                                }
                                """.formatted(username.toUpperCase(), suffix, suffix)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        "User đã tồn tại với username: '" + username.toUpperCase() + "'"));

        assertThat(userRepository.findAll().stream()
                .filter(user -> user.getUsername().equalsIgnoreCase(username)))
                .hasSize(1);
    }

    @Test
    void pendingAccountCannotLoginAndUsesTheSameSafeUnauthorizedContract() throws Exception {
        RegisteredAccount account = registerPendingAccount();

        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(account.username(), account.password())))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Sai tên đăng nhập hoặc mật khẩu"));

        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(account.username(), "definitely-wrong")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Sai tên đăng nhập hoặc mật khẩu"));
    }

    @Test
    void activatedCustomerCanLoginRefreshOnceAndLogoutThroughHttpOnlyCookieContract() throws Exception {
        RegisteredAccount account = registerPendingAccount();
        var user = userRepository.findByUsernameIgnoreCase(account.username()).orElseThrow();
        user.setStatus(UserStatus.ACTIVE);
        user.setEmailVerified(true);
        userRepository.saveAndFlush(user);

        var login = mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(account.email(), account.password())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isString())
                .andExpect(jsonPath("$.refreshToken").doesNotExist())
                .andExpect(cookie().httpOnly("refreshToken", true))
                .andReturn();

        String firstAccessToken = json(login.getResponse().getContentAsString())
                .path("accessToken").asText();
        Cookie firstRefreshCookie = login.getResponse().getCookie("refreshToken");
        assertThat(firstAccessToken).isNotBlank();
        assertThat(firstRefreshCookie).isNotNull();

        var refresh = mockMvc.perform(post("/auth/refresh-token")
                        .cookie(firstRefreshCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isString())
                .andExpect(cookie().httpOnly("refreshToken", true))
                .andReturn();

        String rotatedAccessToken = json(refresh.getResponse().getContentAsString())
                .path("accessToken").asText();
        Cookie rotatedRefreshCookie = refresh.getResponse().getCookie("refreshToken");
        assertThat(rotatedAccessToken).isNotBlank().isNotEqualTo(firstAccessToken);
        assertThat(rotatedRefreshCookie).isNotNull();
        assertThat(rotatedRefreshCookie.getValue()).isNotEqualTo(firstRefreshCookie.getValue());

        assertRejectedRefresh(firstRefreshCookie, Level.WARN,
                "Refresh token đã bị vô hiệu hóa, vui lòng đăng nhập lại", false);

        // The delayed rejection must leave the cookie from the winning request usable.
        var next = mockMvc.perform(post("/auth/refresh-token").cookie(rotatedRefreshCookie))
                .andExpect(status().isOk())
                .andExpect(cookie().httpOnly("refreshToken", true))
                .andReturn().getResponse();
        rotatedRefreshCookie = next.getCookie("refreshToken");
        rotatedAccessToken = json(next.getContentAsString()).path("accessToken").asText();

        mockMvc.perform(post("/auth/logout")
                        .header("Authorization", "Bearer " + rotatedAccessToken)
                        .cookie(rotatedRefreshCookie))
                .andExpect(status().isOk())
                .andExpect(cookie().maxAge("refreshToken", 0));

        assertRejectedRefresh(rotatedRefreshCookie, Level.WARN,
                "Refresh token đã bị vô hiệu hóa, vui lòng đăng nhập lại");
    }

    @Test
    void expiredRefreshCookieRequiresANewLoginAndClearsTheCookie() throws Exception {
        RegisteredAccount account = registerPendingAccount();
        var user = userRepository.findByUsernameIgnoreCase(account.username()).orElseThrow();
        user.setStatus(UserStatus.ACTIVE);
        user.setEmailVerified(true);
        userRepository.saveAndFlush(user);

        var login = mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(account.email(), account.password())))
                .andExpect(status().isOk())
                .andReturn();
        Cookie refresh = login.getResponse().getCookie("refreshToken");
        assertThat(refresh).isNotNull();
        // Keep the real session id and sign a past validity period with the isolated test key.
        var original = SignedJWT.parse(refresh.getValue());
        var past = new JWTClaimsSet.Builder(original.getJWTClaimsSet())
                .issueTime(new Date(System.currentTimeMillis() - 120_000))
                .expirationTime(new Date(System.currentTimeMillis() - 60_000)).build();
        var expired = new SignedJWT(original.getHeader(), past);
        expired.sign(new MACSigner(Base64.getDecoder().decode(refreshKey)));
        refresh.setValue(expired.serialize());
        assertRejectedRefresh(refresh, Level.WARN, "Phiên đăng nhập đã hết hạn, vui lòng đăng nhập lại");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "   ")
    void refreshWithoutCredentialsClearsCookieAndOnlyLogsAtDebug(String value) throws Exception {
        Cookie refresh = value == null ? null : new Cookie("refreshToken", value);
        assertRejectedRefresh(refresh, Level.DEBUG, "Invalid refresh token format");
    }

    @Test
    void malformedRefreshCookieStillWarnsWithoutExposingTheValue() throws Exception {
        assertRejectedRefresh(new Cookie("refreshToken", "invalid-cookie-sentinel"),
                Level.WARN, "Token không còn hợp lệ");
    }

    private void assertRejectedRefresh(Cookie refresh, Level expectedLevel, String message) throws Exception {
        assertRejectedRefresh(refresh, expectedLevel, message, true);
    }

    private void assertRejectedRefresh(Cookie refresh, Level expectedLevel, String message, boolean clearsCookie)
            throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        var originalLevel = logger.getLevel();
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            logger.setLevel(Level.DEBUG);
            var request = post("/auth/refresh-token");
            if (refresh != null) request.cookie(refresh);
            var rejected = mockMvc.perform(request)
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.status").value(401))
                    .andExpect(jsonPath("$.error").value("Unauthorized"))
                    .andExpect(jsonPath("$.message").value(message))
                    .andExpect(jsonPath("$.path").value("/auth/refresh-token"))
                    .andExpect(jsonPath("$.accessToken").doesNotExist())
                    .andExpect(jsonPath("$.refreshToken").doesNotExist());
            if (clearsCookie) {
                rejected.andExpect(cookie().maxAge("refreshToken", 0))
                        .andExpect(cookie().httpOnly("refreshToken", true));
            } else {
                rejected.andExpect(cookie().doesNotExist("refreshToken"));
            }
            assertThat(logs.list).extracting(ILoggingEvent::getLevel).containsExactly(expectedLevel);
            if (refresh != null && !refresh.getValue().isBlank()) {
                assertThat(logs.list.get(0).getFormattedMessage().contains(refresh.getValue())).isFalse();
            }
        } finally {
            logger.detachAppender(logs);
            logger.setLevel(originalLevel);
            logs.stop();
        }
    }

    private RegisteredAccount registerPendingAccount() throws Exception {
        String suffix = suffix();
        String username = "qa_auth_" + suffix;
        String email = username + "@example.test";
        String phone = "08" + suffix;
        String password = "QaPassword123!";

        mockMvc.perform(post("/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "fullName": "QA Authentication",
                                  "username": "%s",
                                  "email": "%s",
                                  "phone": "%s",
                                  "address": "Local QA",
                                  "password": "%s"
                                }
                                """.formatted(username, email, phone, password)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data").isNumber());

        var user = userRepository.findByUsernameIgnoreCase(username).orElseThrow();
        assertThat(user.getStatus()).isEqualTo(UserStatus.PENDING_VERIFICATION);
        assertThat(user.isEmailVerified()).isFalse();
        return new RegisteredAccount(username, email, password);
    }

    private String loginBody(String username, String password) throws Exception {
        return objectMapper.writeValueAsString(
                java.util.Map.of("username", username, "password", password));
    }

    private JsonNode json(String value) throws Exception {
        return objectMapper.readTree(value);
    }

    private String suffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private record RegisteredAccount(String username, String email, String password) {}
}
