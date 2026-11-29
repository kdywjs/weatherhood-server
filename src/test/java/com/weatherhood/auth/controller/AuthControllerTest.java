package com.weatherhood.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.weatherhood.auth.dto.AppleLoginRequest;
import com.weatherhood.auth.dto.ChallengeGrant;
import com.weatherhood.auth.dto.ChallengeResponse;
import com.weatherhood.auth.dto.LoginGrant;
import com.weatherhood.auth.dto.LoginResponse;
import com.weatherhood.auth.dto.OperationResponse;
import com.weatherhood.auth.dto.SessionIdentity;
import com.weatherhood.auth.dto.UserResponse;
import com.weatherhood.auth.service.AppleLoginService;
import com.weatherhood.auth.service.SessionService;
import com.weatherhood.common.response.ApiResponse;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** 로그인 서비스 대역으로 인증 API의 응답 본문과 캐시 제어를 검증한다. */
class AuthControllerTest {
    private static final UUID CHALLENGE_ID = UUID.fromString("10000000-0000-0000-0000-000000000000");
    private static final UUID USER_ID = UUID.fromString("20000000-0000-0000-0000-000000000000");
    private static final Instant EXPIRES_AT = Instant.parse("2026-11-21T03:05:00Z");
    private static final SessionIdentity IDENTITY = new SessionIdentity(USER_ID, "token-hash");

    private final AppleLoginService login = mock(AppleLoginService.class);
    private final SessionService sessions = mock(SessionService.class);
    private final AuthController controller = new AuthController(login, sessions);

    @Test
    void returnsNonceAndExpiryInNonCacheableChallengeResponse() {
        when(login.createChallenge()).thenReturn(new ChallengeGrant(CHALLENGE_ID, "nonce", EXPIRES_AT));

        var response = controller.createAppleChallenge();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody())
                .isEqualTo(ApiResponse.success(new ChallengeResponse(CHALLENGE_ID, "nonce", EXPIRES_AT)));
    }

    @Test
    void returnsNonCacheableBearerGrantWithInternalUserId() {
        when(login.loginWithApple(CHALLENGE_ID, "signed-jwt", "apple-code"))
                .thenReturn(new LoginGrant("session-token", EXPIRES_AT, USER_ID));

        var response = controller.loginWithApple(new AppleLoginRequest(CHALLENGE_ID, "signed-jwt", "apple-code"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody()).isEqualTo(ApiResponse.success(
                new LoginResponse("session-token", "Bearer", EXPIRES_AT, new UserResponse(USER_ID))));
    }

    @Test
    void returnsCurrentInternalUserId() {
        var response = controller.getCurrentUser(IDENTITY);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo(ApiResponse.success(new UserResponse(USER_ID)));
    }

    @Test
    void logsOutCurrentSessionAndReturnsCompletion() {
        var response = controller.logoutSession(IDENTITY);

        verify(sessions).logoutSession(IDENTITY);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo(ApiResponse.success(new OperationResponse(true)));
    }

    @Test
    void deletesCurrentAccountAndReturnsCompletion() {
        var response = controller.deleteAccount(IDENTITY);

        verify(sessions).deleteAccount(IDENTITY);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo(ApiResponse.success(new OperationResponse(true)));
    }
}
