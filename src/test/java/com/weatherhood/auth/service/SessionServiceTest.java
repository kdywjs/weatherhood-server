package com.weatherhood.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.auth.client.AppleAuthClient;
import com.weatherhood.auth.client.AppleIdentityVerifier;
import com.weatherhood.auth.dto.SessionIdentity;
import com.weatherhood.auth.entity.UserAccount;
import com.weatherhood.auth.entity.UserSession;
import com.weatherhood.auth.repository.UserAccountRepository;
import com.weatherhood.auth.repository.UserSessionRepository;
import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.BeanUtils;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

/** 저장소와 시계를 제어해 세션 토큰 확인, 만료 및 폐기 정책을 검증한다. */
class SessionServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-21T03:00:00Z");
    private static final UUID USER_ID = UUID.fromString("20000000-0000-0000-0000-000000000000");
    private static final String TOKEN = "abcdefghijklmnopqrstuvwxyz0123456789abcdefg";
    private static final String HASH = SecretTokens.hashToken(TOKEN);
    private static final String SUBJECT = "apple-subject";
    private static final SessionIdentity IDENTITY = new SessionIdentity(USER_ID, HASH);

    private final UserSessionRepository sessions = mock(UserSessionRepository.class);
    private final UserAccountRepository users = mock(UserAccountRepository.class);
    private final AppleAuthClient apple = mock(AppleAuthClient.class);
    private final AppleIdentityVerifier verifier = mock(AppleIdentityVerifier.class);
    private final TokenCipher cipher = new TokenCipher("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");
    private final Clock clock = mock(Clock.class);
    private final SessionService service = new SessionService(sessions, users, apple, verifier, cipher, clock);

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"too-short", "abcdefghijklmnopqrstuvwxyz0123456789abcdef+"})
    void malformedTokensAreRejectedBeforeStorageLookup(String token) {
        assertThatThrownBy(() -> service.authenticateToken(token))
                .isInstanceOfSatisfying(ApplicationException.class,
                        error -> assertThat(error.code()).isEqualTo(ErrorCode.UNAUTHENTICATED));
        verifyNoInteractions(sessions, users, apple, verifier);
    }

    @Test
    void unknownTokensAreRejected() {
        assertAuthenticationError(ErrorCode.UNAUTHENTICATED);
        verify(sessions).findById(HASH);
        verifyNoInteractions(users, apple, verifier);
    }

    @Test
    void tokenExpiresAtItsStoredDeadline() {
        when(clock.instant()).thenReturn(NOW);
        stubSession(NOW);

        assertAuthenticationError(ErrorCode.UNAUTHENTICATED);

        verifyNoInteractions(users, apple, verifier);
    }

    @Test
    void sessionWithoutOwnerIsRejected() {
        stubActiveSession();

        assertAuthenticationError(ErrorCode.UNAUTHENTICATED);

        verify(sessions, never()).existsById(HASH);
        verifyNoInteractions(apple, verifier);
    }

    @Test
    void sessionDeletedWhileWaitingForOwnerLockIsRejected() {
        stubActiveSession();
        stubUser(NOW);
        when(sessions.existsById(HASH)).thenReturn(false);

        assertAuthenticationError(ErrorCode.UNAUTHENTICATED);

        verifyNoInteractions(apple, verifier);
    }

    @Test
    void sessionExpiryIsRecheckedAfterOwnerLock() {
        stubActiveSession();
        when(clock.instant()).thenReturn(NOW, NOW.plusSeconds(1));
        stubUser(NOW);

        assertAuthenticationError(ErrorCode.UNAUTHENTICATED);

        verifyNoInteractions(apple, verifier);
    }

    @Test
    void recentlyValidatedAccountAuthenticatesWithoutCallingApple() {
        stubActiveSession();
        stubUser(NOW.minusSeconds(86_399));

        assertThat(service.authenticateToken(TOKEN)).isEqualTo(IDENTITY);

        verifyNoInteractions(apple, verifier);
    }

    @Test
    void checksAppleAtOneDayBoundaryAndRecordsSuccessfulValidation() {
        stubActiveSession();
        var user = stubUser(NOW.minusSeconds(86_400));
        stubRefreshIdentity(SUBJECT);

        assertThat(service.authenticateToken(TOKEN)).isEqualTo(IDENTITY);
        assertThat(user.appleValidatedAt()).isEqualTo(NOW);
        assertThat(cipher.decryptToken(user.refreshTokenCiphertext())).isEqualTo("refresh-token");
        verify(apple).validateRefreshToken("refresh-token");
    }

    @Test
    void mismatchedRefreshSubjectInvalidatesAllLocalSessions() {
        stubActiveSession();
        var user = stubUser(NOW.minusSeconds(86_400));
        stubRefreshIdentity("other-subject");

        assertAuthenticationError(ErrorCode.UNAUTHENTICATED);

        verify(sessions).deleteByUserId(USER_ID);
        assertThat(user.appleValidatedAt()).isEqualTo(NOW.minusSeconds(86_400));
    }

    @Test
    void appleRevocationInvalidatesAllLocalSessions() {
        stubActiveSession();
        stubUser(NOW.minusSeconds(86_400));
        when(apple.validateRefreshToken("refresh-token"))
                .thenThrow(new ApplicationException(ErrorCode.INVALID_APPLE_CREDENTIAL));

        assertAuthenticationError(ErrorCode.UNAUTHENTICATED);

        verify(sessions).deleteByUserId(USER_ID);
        verifyNoInteractions(verifier);
    }

    @Test
    void appleOutagePreservesLocalSessionsForRetry() {
        stubActiveSession();
        var user = stubUser(NOW.minusSeconds(86_400));
        when(apple.validateRefreshToken("refresh-token"))
                .thenThrow(new ApplicationException(ErrorCode.AUTH_UNAVAILABLE));

        assertAuthenticationError(ErrorCode.AUTH_UNAVAILABLE);

        verify(sessions, never()).deleteByUserId(USER_ID);
        assertThat(user.appleValidatedAt()).isEqualTo(NOW.minusSeconds(86_400));
    }

    @Test
    void logoutLocksOwnerAndDeletesOnlyCurrentSession() {
        stubUser(NOW);

        service.logoutSession(IDENTITY);

        var order = inOrder(users, sessions);
        order.verify(users).findLockedById(USER_ID);
        order.verify(sessions).deleteById(HASH);
        order.verifyNoMoreInteractions();
        verifyNoInteractions(apple, verifier);
    }

    @Test
    void logoutFailsWhenAccountWasDeletedConcurrently() {
        assertThatThrownBy(() -> service.logoutSession(IDENTITY))
                .isInstanceOfSatisfying(ApplicationException.class,
                        error -> assertThat(error.code()).isEqualTo(ErrorCode.UNAUTHENTICATED));

        verifyNoInteractions(sessions, apple, verifier);
    }

    @Test
    void accountDeletionRevokesAppleCredentialBeforeDeletingOwner() {
        var user = stubUser(NOW);

        service.deleteAccount(IDENTITY);

        var order = inOrder(users, apple);
        order.verify(users).findLockedById(USER_ID);
        order.verify(apple).revokeRefreshToken("refresh-token");
        order.verify(users).delete(user);
    }

    @Test
    void accountDeletionWithMissingOwnerDoesNotCallApple() {
        assertThatThrownBy(() -> service.deleteAccount(IDENTITY))
                .isInstanceOfSatisfying(ApplicationException.class,
                        error -> assertThat(error.code()).isEqualTo(ErrorCode.UNAUTHENTICATED));

        verifyNoInteractions(apple, verifier, sessions);
    }

    @Test
    void accountDeletionFailurePreservesOwner() {
        var user = stubUser(NOW);
        doThrow(new ApplicationException(ErrorCode.AUTH_UNAVAILABLE))
                .when(apple).revokeRefreshToken("refresh-token");

        assertThatThrownBy(() -> service.deleteAccount(IDENTITY))
                .isInstanceOfSatisfying(ApplicationException.class,
                        error -> assertThat(error.code()).isEqualTo(ErrorCode.AUTH_UNAVAILABLE));

        verify(users, never()).delete(user);
    }

    private void stubActiveSession() {
        when(clock.instant()).thenReturn(NOW);
        stubSession(NOW.plusSeconds(1));
        when(sessions.existsById(HASH)).thenReturn(true);
    }

    private void stubSession(Instant expiresAt) {
        when(sessions.findById(HASH)).thenReturn(Optional.of(new UserSession(HASH, USER_ID, expiresAt)));
    }

    private UserAccount stubUser(Instant validatedAt) {
        UserAccount user = BeanUtils.instantiateClass(UserAccount.class);
        ReflectionTestUtils.setField(user, "id", USER_ID);
        ReflectionTestUtils.setField(user, "appleSubject", SUBJECT);
        user.updateAppleCredential(cipher.encryptToken("refresh-token"), validatedAt);
        when(users.findLockedById(USER_ID)).thenReturn(Optional.of(user));
        return user;
    }

    private void stubRefreshIdentity(String subject) {
        when(apple.validateRefreshToken("refresh-token")).thenReturn("refreshed-identity");
        when(verifier.verifyIdentity("refreshed-identity"))
                .thenReturn(Jwt.withTokenValue("refreshed-identity").header("alg", "RS256").subject(subject).build());
    }

    private void assertAuthenticationError(ErrorCode code) {
        assertThatThrownBy(() -> service.authenticateToken(TOKEN))
                .isInstanceOfSatisfying(ApplicationException.class, error -> assertThat(error.code()).isEqualTo(code));
    }
}
