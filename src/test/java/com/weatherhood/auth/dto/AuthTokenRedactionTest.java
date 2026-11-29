package com.weatherhood.auth.dto;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** 인증 정보 객체의 문자열 표현에서 자격 증명이 가려지는지 검증한다. */
class AuthTokenRedactionTest {
    private static final String IDENTITY_TOKEN = "secret-identity";
    private static final String AUTHORIZATION_CODE = "secret-code";
    private static final String REFRESH_TOKEN = "secret-refresh";
    private static final String ACCESS_TOKEN = "secret-session";
    private static final String NONCE = "secret-nonce";

    @ParameterizedTest
    @MethodSource("credentialObjects")
    void credentialObjectsRedactSecretsFromLogs(Object credential) {
        assertThat(credential.toString())
                .contains("redacted")
                .doesNotContain(IDENTITY_TOKEN, AUTHORIZATION_CODE, REFRESH_TOKEN, ACCESS_TOKEN, NONCE);
    }

    static Stream<Object> credentialObjects() {
        var id = UUID.fromString("10000000-0000-0000-0000-000000000000");
        var expiresAt = Instant.parse("2026-11-21T03:05:00Z");
        return Stream.of(
                new AppleLoginRequest(id, IDENTITY_TOKEN, AUTHORIZATION_CODE),
                new AppleTokens(IDENTITY_TOKEN, REFRESH_TOKEN),
                new ChallengeGrant(id, NONCE, expiresAt),
                new ChallengeResponse(id, NONCE, expiresAt),
                new LoginGrant(ACCESS_TOKEN, expiresAt, id),
                new LoginResponse(ACCESS_TOKEN, "Bearer", expiresAt, new UserResponse(id)));
    }
}
