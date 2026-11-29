package com.weatherhood.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.auth.client.AppleAuthClient;
import com.weatherhood.auth.client.AppleIdentityVerifier;
import com.weatherhood.auth.dto.AppleTokens;
import com.weatherhood.auth.entity.LoginChallenge;
import com.weatherhood.auth.entity.UserAccount;
import com.weatherhood.auth.entity.UserSession;
import com.weatherhood.auth.repository.LoginChallengeRepository;
import com.weatherhood.auth.repository.UserAccountRepository;
import com.weatherhood.auth.repository.UserSessionRepository;
import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.BeanUtils;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

/** 저장소와 Apple 연동 대역으로 로그인 챌린지 소비와 세션 발급 규칙을 검증한다. */
class AppleLoginServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-21T03:00:00Z");
    private static final UUID CHALLENGE_ID = UUID.fromString("10000000-0000-0000-0000-000000000000");
    private static final UUID USER_ID = UUID.fromString("20000000-0000-0000-0000-000000000000");
    private static final String SUBJECT = "apple-subject";
    private static final String NONCE = "device-nonce";

    private final LoginChallengeRepository challenges = mock(LoginChallengeRepository.class);
    private final UserAccountRepository users = mock(UserAccountRepository.class);
    private final UserSessionRepository sessions = mock(UserSessionRepository.class);
    private final AppleIdentityVerifier verifier = mock(AppleIdentityVerifier.class);
    private final AppleAuthClient apple = mock(AppleAuthClient.class);
    private final TokenCipher cipher = mock(TokenCipher.class);
    private final AppleLoginService login = new AppleLoginService(challenges, users, sessions, verifier, apple, cipher,
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void createsChallengeWithFiveMinuteExpiryAndStoresOnlyNonceHash() {
        var grant = login.createChallenge();

        var challenge = ArgumentCaptor.forClass(LoginChallenge.class);
        verify(challenges).save(challenge.capture());
        assertThat(grant.id()).isNotNull();
        assertThat(grant.nonce()).matches("[A-Za-z0-9_-]{43}");
        assertThat(grant.expiresAt()).isEqualTo(NOW.plusSeconds(300));
        assertThat(challenge.getValue())
                .hasFieldOrPropertyWithValue("id", grant.id())
                .hasFieldOrPropertyWithValue("nonceHash", SecretTokens.hashToken(grant.nonce()))
                .hasFieldOrPropertyWithValue("expiresAt", grant.expiresAt());
    }

    @Test
    void issuesSessionAfterConsumingChallengeAndUpdatingAppleCredential() {
        stubChallenge(NOW.plusSeconds(1));
        stubExchange(SUBJECT, NONCE);
        when(challenges.consumeChallenge(CHALLENGE_ID, NOW)).thenReturn(1);
        when(cipher.encryptToken("refresh-token")).thenReturn("encrypted-refresh");
        var user = BeanUtils.instantiateClass(UserAccount.class);
        ReflectionTestUtils.setField(user, "id", USER_ID);
        user.updateDefaultRegion("seoul");
        when(users.findLockedByAppleSubject(SUBJECT)).thenReturn(Optional.of(user));

        var grant = login.loginWithApple(CHALLENGE_ID, "device-identity", "code");

        var session = ArgumentCaptor.forClass(UserSession.class);
        var order = inOrder(challenges, cipher, users, sessions);
        order.verify(challenges).consumeChallenge(CHALLENGE_ID, NOW);
        order.verify(cipher).encryptToken("refresh-token");
        order.verify(users).insertAccountIfAbsent(any(UUID.class), eq(SUBJECT), eq("encrypted-refresh"), eq(NOW));
        order.verify(users).findLockedByAppleSubject(SUBJECT);
        order.verify(sessions).save(session.capture());

        assertThat(user.refreshTokenCiphertext()).isEqualTo("encrypted-refresh");
        assertThat(user.appleValidatedAt()).isEqualTo(NOW);
        assertThat(user.defaultRegionId()).isEqualTo("seoul");
        assertThat(grant.userId()).isEqualTo(USER_ID);
        assertThat(grant.token()).matches("[A-Za-z0-9_-]{43}");
        assertThat(grant.expiresAt()).isEqualTo(NOW.plus(Duration.ofDays(30)));
        assertThat(ReflectionTestUtils.getField(session.getValue(), "tokenHash"))
                .isEqualTo(SecretTokens.hashToken(grant.token()));
        assertThat(session.getValue().userId()).isEqualTo(USER_ID);
        assertThat(session.getValue().expiresAt()).isEqualTo(grant.expiresAt());
    }

    @Test
    void rejectsMissingChallengeBeforeCheckingAppleCredentials() {
        assertInvalidAppleCredential();
        verifyNoInteractions(verifier, apple, cipher, users, sessions);
    }

    @Test
    void rejectsChallengeAtExpiryBeforeCheckingAppleCredentials() {
        stubChallenge(NOW);

        assertInvalidAppleCredential();

        verifyNoInteractions(verifier, apple, cipher, users, sessions);
    }

    @ParameterizedTest
    @MethodSource("invalidNonces")
    void rejectsDeviceNonceBeforeExchangingCode(Object nonce) {
        stubChallenge(NOW.plusSeconds(1));
        when(verifier.verifyIdentity("device-identity")).thenReturn(identity(SUBJECT, nonce));

        assertInvalidAppleCredential();

        verifyNoInteractions(apple, cipher, users, sessions);
    }

    static Stream<Arguments> invalidNonces() {
        return Stream.of(Arguments.of((Object) null), Arguments.of(123), Arguments.of("other-nonce"));
    }

    @ParameterizedTest
    @MethodSource("mismatchedExchanges")
    void rejectsExchangedIdentityBeforeConsumingChallenge(String subject, String nonce) {
        stubChallenge(NOW.plusSeconds(1));
        stubExchange(subject, nonce);

        assertInvalidAppleCredential();

        verify(challenges).findById(CHALLENGE_ID);
        verifyNoMoreInteractions(challenges);
        verifyNoInteractions(cipher, users, sessions);
    }

    static Stream<Arguments> mismatchedExchanges() {
        return Stream.of(Arguments.of("other-subject", NONCE), Arguments.of(SUBJECT, "other-nonce"));
    }

    @Test
    void rejectsChallengeConsumedByAnotherRequestBeforeWritingCredentials() {
        stubChallenge(NOW.plusSeconds(1));
        stubExchange(SUBJECT, NONCE);
        when(challenges.consumeChallenge(CHALLENGE_ID, NOW)).thenReturn(0);

        assertInvalidAppleCredential();

        verifyNoInteractions(cipher, users, sessions);
    }

    private void stubChallenge(Instant expiresAt) {
        when(challenges.findById(CHALLENGE_ID))
                .thenReturn(Optional.of(new LoginChallenge(CHALLENGE_ID, SecretTokens.hashToken(NONCE), expiresAt)));
    }

    private void stubExchange(String subject, Object nonce) {
        when(verifier.verifyIdentity("device-identity")).thenReturn(identity(SUBJECT, NONCE));
        when(apple.exchangeAuthorizationCode("code"))
                .thenReturn(new AppleTokens("exchanged-identity", "refresh-token"));
        when(verifier.verifyIdentity("exchanged-identity")).thenReturn(identity(subject, nonce));
    }

    private Jwt identity(String subject, Object nonce) {
        var token = Jwt.withTokenValue("test-jwt").header("alg", "RS256").subject(subject);
        if (nonce != null) {
            token.claim("nonce", nonce);
        }
        return token.build();
    }

    private void assertInvalidAppleCredential() {
        assertThatThrownBy(() -> login.loginWithApple(CHALLENGE_ID, "device-identity", "code"))
                .isInstanceOfSatisfying(ApplicationException.class,
                        error -> assertThat(error.code()).isEqualTo(ErrorCode.INVALID_APPLE_CREDENTIAL));
    }
}
