package com.weatherhood.auth.service;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.weatherhood.auth.repository.LoginChallengeRepository;
import com.weatherhood.auth.repository.UserSessionRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** 고정 시계와 저장소 대역으로 만료된 챌린지와 세션의 정리 기준을 검증한다. */
class ExpiredCredentialCleanerTest {
    @Test
    void cleansExpiredChallengesAndSessionsUsingClockCutoff() {
        var now = Instant.parse("2026-11-21T03:00:00Z");
        var challenges = mock(LoginChallengeRepository.class);
        var sessions = mock(UserSessionRepository.class);
        var cleaner = new ExpiredCredentialCleaner(challenges, sessions, Clock.fixed(now, ZoneOffset.UTC));

        cleaner.deleteExpiredCredentials();

        verify(challenges).deleteExpiredChallenges(now);
        verify(sessions).deleteExpiredSessions(now);
    }
}
