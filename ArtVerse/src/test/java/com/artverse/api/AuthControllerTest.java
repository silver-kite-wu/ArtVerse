package com.artverse.api;

import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import com.artverse.api.dto.AuthDtos.ChallengeConfigResponse;
import com.artverse.api.dto.AuthDtos.LoginRequest;
import com.artverse.api.dto.AuthDtos.RegisterRequest;
import com.artverse.api.dto.AuthDtos.SessionResponse;
import com.artverse.application.AuthService;
import com.artverse.application.CurrentUserService;
import com.artverse.application.RefreshTokenService;
import com.artverse.application.RefreshTokenService.Consumption;
import com.artverse.common.BusinessException;
import com.artverse.domain.User;
import com.artverse.security.AuthCookieService;
import com.artverse.security.AuthErrorCodes;
import com.artverse.security.AuthGuardService;
import com.artverse.security.GraphicCaptchaService;
import com.artverse.api.dto.AuthDtos.CaptchaImageResponse;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("AuthController")
class AuthControllerTest {

    @Mock
    private AuthService authService;
    @Mock
    private CurrentUserService currentUserService;
    @Mock
    private RefreshTokenService refreshTokenService;
    @Mock
    private AuthCookieService authCookieService;
    @Mock
    private AuthGuardService authGuardService;
    @Mock
    private GraphicCaptchaService graphicCaptchaService;
    @InjectMocks
    private AuthController controller;

    private MockedStatic<StpUtil> stpUtil;

    @BeforeEach
    void setUp() {
        stpUtil = org.mockito.Mockito.mockStatic(StpUtil.class);
    }

    @AfterEach
    void tearDown() {
        stpUtil.close();
    }

    @Test
    @DisplayName("returns the public challenge configuration")
    void challengeConfig() {
        when(authGuardService.isChallengeEnabled()).thenReturn(true);
        when(authGuardService.provider()).thenReturn("graphic-captcha");
        when(authGuardService.siteKey()).thenReturn("");
        when(authGuardService.requiresRegistrationChallenge()).thenReturn(true);

        ResponseEntity<ChallengeConfigResponse> result = controller.challengeConfig();

        assertThat(result.getBody()).isEqualTo(new ChallengeConfigResponse(true, "graphic-captcha", "", true));
    }

    @Test
    @DisplayName("returns a captcha image for the login page")
    void captchaImage() {
        when(graphicCaptchaService.generate()).thenReturn(
                new GraphicCaptchaService.CaptchaImage("captcha-uuid", "data:image/png;base64,abc"));

        ResponseEntity<CaptchaImageResponse> result = controller.captchaImage();

        assertThat(result.getBody()).isEqualTo(new CaptchaImageResponse("captcha-uuid", "data:image/png;base64,abc"));
    }

    @Test
    @DisplayName("session probe returns 200 for guests without a refresh cookie")
    void sessionForGuest() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        stpUtil.when(StpUtil::isLogin).thenReturn(false);

        ResponseEntity<SessionResponse> result = controller.session(request);

        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(result.getBody()).isEqualTo(new SessionResponse(false, null, false));
    }

    @Test
    @DisplayName("session probe reports a refreshable guest when the refresh cookie exists")
    void sessionForRefreshableGuest() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        stpUtil.when(StpUtil::isLogin).thenReturn(false);
        when(authCookieService.readRefreshToken(request)).thenReturn("refresh-token");
        when(refreshTokenService.isActive("refresh-token")).thenReturn(true);

        ResponseEntity<SessionResponse> result = controller.session(request);

        assertThat(result.getBody()).isEqualTo(new SessionResponse(false, null, true));
    }

    @Test
    @DisplayName("session probe stays silent for a guest whose refresh cookie is no longer valid")
    void sessionForStaleRefreshCookie() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        stpUtil.when(StpUtil::isLogin).thenReturn(false);
        when(authCookieService.readRefreshToken(request)).thenReturn("stale-token");

        ResponseEntity<SessionResponse> result = controller.session(request);

        assertThat(result.getBody()).isEqualTo(new SessionResponse(false, null, false));
    }

    @Test
    @DisplayName("session probe returns the cached user for a logged-in session")
    void sessionForLoggedInUser() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        User user = new User();
        user.setId(3L);
        user.setUsername("alice");
        user.setEmail("alice@example.com");
        stpUtil.when(StpUtil::isLogin).thenReturn(true);
        when(currentUserService.requireCurrentUser()).thenReturn(user);

        ResponseEntity<SessionResponse> result = controller.session(request);

        assertThat(result.getBody().authenticated()).isTrue();
        assertThat(result.getBody().refreshable()).isFalse();
        assertThat(result.getBody().user().id()).isEqualTo(3L);
        assertThat(result.getBody().user().username()).isEqualTo("alice");
    }

    @Nested
    @DisplayName("login")
    class Login {

        @Test
        @DisplayName("issues a session cookie and clears failure counters on success")
        void success() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            User user = new User();
            user.setId(9L);
            user.setUsername("alice");
            when(authService.login("alice@example.com", "SecurePass123")).thenReturn(user);
            when(refreshTokenService.issue(9L)).thenReturn("refresh-token");
            when(refreshTokenService.getTimeoutSeconds()).thenReturn(43_200L);
            SaTokenInfo tokenInfo = new SaTokenInfo();
            tokenInfo.setTokenTimeout(3_600);
            stpUtil.when(StpUtil::getTokenInfo).thenReturn(tokenInfo);
            when(authGuardService.isPasswordLoginLocked("alice@example.com")).thenReturn(false);
            when(authGuardService.requiresPasswordChallenge("alice@example.com")).thenReturn(false);

            var result = controller.login(new LoginRequest("alice@example.com", "SecurePass123", null), request, response);

            verify(authGuardService).enforceLoginRisk("alice@example.com", request);
            verify(authGuardService).clearPasswordFailures("alice@example.com");
            verify(authGuardService).clearLoginAttempts("alice@example.com", request);
            stpUtil.verify(() -> StpUtil.login(9L, "PC"));
            verify(authCookieService).writeRefreshCookie(response, "refresh-token", 43_200L);
            assertThat(result.getBody().authenticated()).isTrue();
            assertThat(result.getBody().tokenTimeout()).isEqualTo(3_600);
        }

        @Test
        @DisplayName("records a failed login attempt on 401")
        void recordsFailureOn401() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            when(authGuardService.isPasswordLoginLocked("alice@example.com")).thenReturn(false);
            when(authGuardService.requiresPasswordChallenge("alice@example.com")).thenReturn(false);
            when(authGuardService.recordLoginAttemptFailure("alice@example.com", request)).thenReturn(0L);
            when(authService.login("alice@example.com", "wrong-password"))
                    .thenThrow(new BusinessException(401, "邮箱或密码错误"));

            assertThatThrownBy(() -> controller.login(new LoginRequest("alice@example.com", "wrong-password", null), request, response))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("邮箱或密码错误");

            verify(authGuardService).recordPasswordFailure("alice@example.com");
            verify(authGuardService).recordLoginAttemptFailure("alice@example.com", request);
            verify(authCookieService, never()).writeRefreshCookie(any(HttpServletResponse.class), any(), any(Long.class));
        }

        @Test
        @DisplayName("returns 429 with the remaining wait time when failed attempts exceed the limit")
        void rateLimitedAfterTooManyFailures() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            when(authGuardService.isPasswordLoginLocked("alice@example.com")).thenReturn(false);
            when(authGuardService.requiresPasswordChallenge("alice@example.com")).thenReturn(false);
            when(authGuardService.recordLoginAttemptFailure("alice@example.com", request)).thenReturn(42L);
            when(authService.login("alice@example.com", "wrong-password"))
                    .thenThrow(new BusinessException(401, "邮箱或密码错误"));

            assertThatThrownBy(() -> controller.login(new LoginRequest("alice@example.com", "wrong-password", null), request, response))
                    .isInstanceOf(BusinessException.class)
                    .matches(ex -> ((BusinessException) ex).getStatus() == 429)
                    .matches(ex -> Integer.valueOf(AuthErrorCodes.AUTH_RATE_LIMITED).equals(((BusinessException) ex).getCode()))
                    .hasMessageContaining("42");
        }

        @Test
        @DisplayName("a correct password still succeeds after earlier failures when under the limit")
        void successAfterEarlierFailures() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            User user = new User();
            user.setId(9L);
            user.setUsername("alice");
            when(authGuardService.isPasswordLoginLocked("alice@example.com")).thenReturn(false);
            when(authGuardService.requiresPasswordChallenge("alice@example.com")).thenReturn(false);
            when(authService.login("alice@example.com", "SecurePass123")).thenReturn(user);
            when(refreshTokenService.issue(9L)).thenReturn("refresh-token");
            when(refreshTokenService.getTimeoutSeconds()).thenReturn(43_200L);
            SaTokenInfo tokenInfo = new SaTokenInfo();
            tokenInfo.setTokenTimeout(3_600);
            stpUtil.when(StpUtil::getTokenInfo).thenReturn(tokenInfo);

            var result = controller.login(new LoginRequest("alice@example.com", "SecurePass123", null), request, response);

            assertThat(result.getBody().authenticated()).isTrue();
            verify(authGuardService).clearLoginAttempts("alice@example.com", request);
        }

        @Test
        @DisplayName("rejects password login with 40304 when failures exceed the limit")
        void rejectsWhenPasswordLoginLocked() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            when(authGuardService.isPasswordLoginLocked("alice@example.com")).thenReturn(true);

            assertThatThrownBy(() -> controller.login(new LoginRequest("alice@example.com", "SecurePass123", null), request, response))
                    .isInstanceOf(BusinessException.class)
                    .matches(ex -> ((BusinessException) ex).getStatus() == 403)
                    .matches(ex -> Integer.valueOf(AuthErrorCodes.PASSWORD_LOGIN_LOCKED).equals(((BusinessException) ex).getCode()));

            verify(authService, never()).login(any(), any());
            verify(authCookieService, never()).writeRefreshCookie(any(HttpServletResponse.class), any(), any(Long.class));
        }

        @Test
        @DisplayName("enforces graphic challenge when failures reach the challenge threshold")
        void enforcesChallengeWhenRequired() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            User user = new User();
            user.setId(9L);
            user.setUsername("alice");
            when(authGuardService.isPasswordLoginLocked("alice@example.com")).thenReturn(false);
            when(authGuardService.requiresPasswordChallenge("alice@example.com")).thenReturn(true);
            when(authService.login("alice@example.com", "SecurePass123")).thenReturn(user);
            when(refreshTokenService.issue(9L)).thenReturn("refresh-token");
            when(refreshTokenService.getTimeoutSeconds()).thenReturn(43_200L);
            SaTokenInfo tokenInfo = new SaTokenInfo();
            tokenInfo.setTokenTimeout(3_600);
            stpUtil.when(StpUtil::getTokenInfo).thenReturn(tokenInfo);

            controller.login(new LoginRequest("alice@example.com", "SecurePass123", "challenge-token"), request, response);

            verify(authGuardService).recordPasswordFailure("alice@example.com");
            verify(authGuardService).enforcePasswordChallenge("challenge-token", request);
        }

        @Test
        @DisplayName("marks challenge required (40301) on a failed login after the threshold")
        void flagsChallengeRequiredOn401() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            when(authGuardService.isPasswordLoginLocked("alice@example.com")).thenReturn(false);
            // 入口检查时尚未达到阈值，记录失败后达到 → catch 中标记 40301
            when(authGuardService.requiresPasswordChallenge("alice@example.com")).thenReturn(false, true);
            when(authGuardService.recordLoginAttemptFailure("alice@example.com", request)).thenReturn(0L);
            when(authService.login("alice@example.com", "wrong-password"))
                    .thenThrow(new BusinessException(401, "邮箱或密码错误"));

            assertThatThrownBy(() -> controller.login(new LoginRequest("alice@example.com", "wrong-password", null), request, response))
                    .isInstanceOf(BusinessException.class)
                    .matches(ex -> ((BusinessException) ex).getStatus() == 401)
                    .matches(ex -> Integer.valueOf(AuthErrorCodes.CHALLENGE_REQUIRED).equals(((BusinessException) ex).getCode()));

            verify(authGuardService).recordPasswordFailure("alice@example.com");
        }
    }

    @Nested
    @DisplayName("register")
    class Register {

        @Test
        @DisplayName("enforces human verification before creating an account")
        void enforcesChallenge() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            User user = new User();
            user.setId(5L);
            user.setUsername("alice");
            when(authService.register("alice", "alice@example.com", "SecurePass123", "123456")).thenReturn(user);
            when(refreshTokenService.issue(5L)).thenReturn("refresh-token");
            when(refreshTokenService.getTimeoutSeconds()).thenReturn(43_200L);
            SaTokenInfo tokenInfo = new SaTokenInfo();
            tokenInfo.setTokenTimeout(3_600);
            stpUtil.when(StpUtil::getTokenInfo).thenReturn(tokenInfo);

            controller.register(new RegisterRequest("alice", "alice@example.com", "SecurePass123", "123456", "token"), request, response);

            verify(authGuardService).enforceRegistrationChallenge("token", request);
            verify(authCookieService).writeRefreshCookie(response, "refresh-token", 43_200L);
        }
    }

    @Nested
    @DisplayName("refresh")
    class Refresh {

        @Test
        @DisplayName("restores a session from the refresh cookie")
        void restoresSessionFromCookie() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            when(authCookieService.readRefreshToken(request)).thenReturn("cookie-token");
            when(refreshTokenService.consume("cookie-token", null)).thenReturn(Consumption.valid(1L));
            when(refreshTokenService.issue(1L)).thenReturn("rotated-token");
            when(refreshTokenService.getTimeoutSeconds()).thenReturn(43_200L);
            stpUtil.when(StpUtil::isLogin).thenReturn(false);
            SaTokenInfo tokenInfo = new SaTokenInfo();
            tokenInfo.setTokenTimeout(1_800);
            stpUtil.when(StpUtil::getTokenInfo).thenReturn(tokenInfo);

            var result = controller.refresh(request, response);

            stpUtil.verify(() -> StpUtil.login(1L, "PC"));
            verify(authCookieService).writeRefreshCookie(response, "rotated-token", 43_200L);
            assertThat(result.getBody().authenticated()).isTrue();
        }

        @Test
        @DisplayName("does not restore a session from a request body token")
        void rejectsBodyTokenWithoutRefreshCookie() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            when(authCookieService.readRefreshToken(request)).thenReturn(null);
            stpUtil.when(StpUtil::isLogin).thenReturn(false);

            assertThatThrownBy(() -> controller.refresh(request, response))
                    .isInstanceOf(BusinessException.class)
                    .matches(ex -> ((BusinessException) ex).getStatus() == 401);

            verify(refreshTokenService, never()).consume(anyString(), any());
        }

        @Test
        @DisplayName("returns AUTH_EXPIRED when no session and no refresh token exist")
        void missingSessionAndToken() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            MockHttpServletResponse response = new MockHttpServletResponse();
            when(authCookieService.readRefreshToken(request)).thenReturn(null);
            stpUtil.when(StpUtil::isLogin).thenReturn(false);

            assertThatThrownBy(() -> controller.refresh(request, response))
                    .isInstanceOf(BusinessException.class)
                    .matches(ex -> ((BusinessException) ex).getStatus() == 401)
                    .matches(ex -> Integer.valueOf(AuthErrorCodes.AUTH_EXPIRED).equals(((BusinessException) ex).getCode()));
        }
    }

    @Test
    @DisplayName("logout clears the refresh cookie and revokes refresh tokens")
    void logoutClearsCookie() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        stpUtil.when(StpUtil::isLogin).thenReturn(true);
        stpUtil.when(StpUtil::getLoginIdAsLong).thenReturn(8L);

        controller.logout(response);

        verify(refreshTokenService).revokeAll(8L);
        verify(authCookieService).clearRefreshCookie(response);
        stpUtil.verify(StpUtil::logout);
    }
}
