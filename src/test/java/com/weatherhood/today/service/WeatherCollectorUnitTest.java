package com.weatherhood.today.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.common.exception.ErrorCode;
import com.weatherhood.common.metrics.WeatherMetricsCoverage;
import com.weatherhood.today.client.WeatherProvider;
import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.client.WeatherProvider.Result;
import com.weatherhood.today.dto.PollutantReading;
import com.weatherhood.today.dto.SunEvent;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.entity.WeatherRegion;
import com.weatherhood.today.exception.WeatherCollectionException;
import com.weatherhood.today.exception.WeatherProviderException;
import com.weatherhood.today.exception.WeatherProviderException.Reason;
import com.weatherhood.today.repository.WeatherStore;
import com.weatherhood.weekly.batch.MidRangeStore;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;

/** 공급처와 저장소 대역으로 수집의 호출 제한, 동시 작업 공유와 재시도 상태를 검증한다. */
class WeatherCollectorUnitTest {
    private static final OffsetDateTime MIDNIGHT = OffsetDateTime.parse("2026-11-29T00:00:00+09:00");
    private static final OffsetDateTime NOW = MIDNIGHT.plusMinutes(30);
    private static final String GRID = "60,127";
    private static final String SUN = "37.5,127.0";
    private static final Request SUN_REQUEST = new Request(WeatherSource.SUN, SUN, MIDNIGHT);
    private static final WeatherRegion SUN_ONLY =
            new WeatherRegion("seoul", "서울", true, null, null, null, null, 37.5, 127.0);
    private static final Result EMPTY = new Result(List.of(), false);
    private final WeatherStore store = mock(WeatherStore.class);
    private final WeatherProvider provider = mock(WeatherProvider.class);
    private final WeatherMetricsCoverage coverage = mock(WeatherMetricsCoverage.class);
    private final ExecutorService inlineWriter = mock(ExecutorService.class);
    private final WeatherCollectionMetrics metrics = new WeatherCollectionMetrics(store, coverage, inlineWriter);
    private final WeatherCollector collector = new WeatherCollector(store, provider, metrics, 1000, 500, 10000);

    @BeforeEach
    void runMetricsTasksInline() {
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(inlineWriter).execute(any(Runnable.class));
    }

    @AfterEach
    void closeCollector() {
        collector.close();
    }

    @ParameterizedTest
    @CsvSource({"0, 1, 1", "1, -1, 1", "1, 1, 0"})
    void requiresAPositiveDailyLimitForEachProvider(int kmaLimit, int airLimit, int kasiLimit) {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> new WeatherCollector(store, provider, metrics, kmaLimit, airLimit, kasiLimit))
                .withMessage("Provider daily limits must be positive");
    }

    @Test
    void coalescesBackgroundRefreshesForTheSameKeyWhileAnotherKeyCanRun() {
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var otherKey = new CountDownLatch(1);
        Runnable duplicate = mock(Runnable.class);

        try {
            collector.refreshInBackground("seoul", () -> {
                started.countDown();
                waitFor(finish);
            });
            waitFor(started);
            collector.refreshInBackground("seoul", duplicate);
            collector.refreshInBackground("busan", otherKey::countDown);
            waitFor(otherKey);
            verifyNoInteractions(duplicate);
        } finally {
            finish.countDown();
        }
    }

    @Test
    void successfulSunCollectionRecordsNextAttemptForTheFollowingDay() {
        allowReservations();
        var sunrise = new WeatherDatum(WeatherSource.SUN, SUN, WeatherField.SUNRISE, MIDNIGHT, MIDNIGHT,
                new SunEvent(MIDNIGHT.plusHours(7), "서울", 37.5, 127.0));
        when(store.startCollectionAttempt(eq(SUN_REQUEST), isNull(), any(OffsetDateTime.class))).thenReturn(83L);
        when(provider.fetchWeatherData(SUN_REQUEST)).thenReturn(new Result(List.of(sunrise), true));

        assertThat(collector.collectRequiredWeatherData(SUN_ONLY, NOW.toLocalDate(), NOW, List.of()))
                .containsExactly(sunrise);

        verify(store).tryReserveProviderCall("kasi", NOW.toLocalDate(), 10000);
        verify(store).finishCollectionAttempt(eq(83L), eq("SUCCESS"), isNull(), any(OffsetDateTime.class));
        verify(store).saveWeatherData(eq(List.of(sunrise)), any(OffsetDateTime.class));
        verify(store).recordCollectionAttempt(SUN_REQUEST.key(), NOW, MIDNIGHT.plusDays(1), true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void metricsWriteFailureDoesNotPreventFetchingOrSavingWeather(boolean failsAtStart) {
        allowReservations();
        var sunrise = new WeatherDatum(WeatherSource.SUN, SUN, WeatherField.SUNRISE, MIDNIGHT, MIDNIGHT,
                new SunEvent(MIDNIGHT.plusHours(7), "서울", 37.5, 127.0));
        var error = new DataAccessResourceFailureException("metrics table unavailable");
        if (failsAtStart) {
            when(store.startCollectionAttempt(eq(SUN_REQUEST), isNull(), any(OffsetDateTime.class))).thenThrow(error);
        } else {
            when(store.startCollectionAttempt(eq(SUN_REQUEST), isNull(), any(OffsetDateTime.class))).thenReturn(83L);
            doThrow(error).when(store)
                    .finishCollectionAttempt(eq(83L), eq("SUCCESS"), isNull(), any(OffsetDateTime.class));
        }
        when(provider.fetchWeatherData(SUN_REQUEST)).thenReturn(new Result(List.of(sunrise), true));

        assertThat(collector.collectRequiredWeatherData(SUN_ONLY, NOW.toLocalDate(), NOW, List.of()))
                .containsExactly(sunrise);
        verify(provider).fetchWeatherData(SUN_REQUEST);
        verify(store).saveWeatherData(eq(List.of(sunrise)), any(OffsetDateTime.class));
        verify(coverage).markSupplyLoss(any(OffsetDateTime.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void blockedMetricsWriteDoesNotDelayProviderOrWeatherSave(boolean blocksAtStart) {
        allowReservations();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sunrise = new WeatherDatum(WeatherSource.SUN, SUN, WeatherField.SUNRISE, MIDNIGHT, MIDNIGHT,
                new SunEvent(MIDNIGHT.plusHours(7), "서울", 37.5, 127.0));
        if (blocksAtStart) {
            when(store.startCollectionAttempt(eq(SUN_REQUEST), isNull(), any())).thenAnswer(invocation -> {
                started.countDown();
                waitFor(release);
                throw new QueryTimeoutException("start held by metrics lock");
            });
        } else {
            when(store.startCollectionAttempt(eq(SUN_REQUEST), isNull(), any())).thenReturn(1L);
            doAnswer(invocation -> {
                started.countDown();
                waitFor(release);
                throw new QueryTimeoutException("finish held by metrics lock");
            }).when(store).finishCollectionAttempt(eq(1L), eq("SUCCESS"), isNull(), any());
        }
        when(provider.fetchWeatherData(SUN_REQUEST)).thenAnswer(invocation -> {
            if (blocksAtStart) {
                waitFor(started);
            }
            return new Result(List.of(sunrise), true);
        });
        var asyncMetrics = new WeatherCollectionMetrics(store, coverage);
        var asyncCollector = new WeatherCollector(store, provider, asyncMetrics, 1000, 500, 10000);
        try {
            assertThat(asyncCollector.collectRequiredWeatherData(SUN_ONLY, NOW.toLocalDate(), NOW, List.of()))
                    .containsExactly(sunrise);
            waitFor(started);
            verify(store).saveWeatherData(eq(List.of(sunrise)), any(OffsetDateTime.class));
        } finally {
            release.countDown();
            asyncCollector.close();
            asyncMetrics.close();
        }
        verify(coverage).markSupplyLoss(any(OffsetDateTime.class));
    }

    @Test
    void checksCooldownAgainAfterAcquiringProviderPermit() {
        when(store.findNextAttemptTime(SUN_REQUEST.key())).thenReturn(null, NOW.plusMinutes(1));

        collector.refreshTimelineSun(SUN, MIDNIGHT, NOW);

        verify(store, times(2)).findNextAttemptTime(SUN_REQUEST.key());
        verify(store, never()).tryReserveProviderCall(anyString(), any(), anyInt());
        verifyNoInteractions(provider);
    }

    @Test
    void skipsExpiredTimelineRefreshBeforeConsultingStorageOrProvider() {
        collector.refreshTimelineSun(SUN, MIDNIGHT, NOW, System.nanoTime());

        verifyNoInteractions(store, provider);
    }

    @Test
    void exhaustedDailyQuotaBlocksOtherLocationsUntilNextKoreanDay() {
        when(store.tryReserveProviderCall("kasi", NOW.toLocalDate().plusDays(1), 10000)).thenReturn(true);
        var tomorrow = new Request(WeatherSource.SUN, SUN, MIDNIGHT.plusDays(1));
        when(provider.fetchWeatherData(tomorrow)).thenReturn(EMPTY);

        collector.refreshTimelineSun(SUN, MIDNIGHT, NOW);
        collector.refreshTimelineSun("35.0,129.0", MIDNIGHT, NOW.plusMinutes(1));
        collector.refreshTimelineSun(SUN, MIDNIGHT.plusDays(1), MIDNIGHT.plusDays(1));

        verify(store).tryReserveProviderCall("kasi", NOW.toLocalDate(), 10000);
        verify(store).tryReserveProviderCall("kasi", NOW.toLocalDate().plusDays(1), 10000);
        verify(provider).fetchWeatherData(tomorrow);
        verify(provider, times(1)).fetchWeatherData(any());
    }

    @Test
    void midRangeAuthenticationFailureBlocksOnlyTheAffectedWeatherProduct() {
        allowReservations();
        var midStore = mock(MidRangeStore.class);
        collector.setMidRangeStore(midStore);
        when(midStore.claim(any(), any(), anyBoolean(), anyInt(), anyInt())).thenAnswer(invocation ->
                Optional.of(new MidRangeStore.Claim(invocation.getArgument(0), UUID.randomUUID())));
        when(midStore.finish(any(), any(), any(), anyString(), org.mockito.ArgumentMatchers.anyLong(), anyBoolean()))
                .thenReturn(true);
        var release = MIDNIGHT.minusHours(6);
        var land = new Request(WeatherSource.MID_LAND, "11B00000", release);
        var temperatures = new Request(WeatherSource.MID_TEMP, "11B10101", release);
        var shortRange = new Request(WeatherSource.SHORT, GRID, MIDNIGHT.minusHours(1));
        when(provider.fetchWeatherData(any())).thenReturn(EMPTY);
        when(provider.fetchWeatherData(land))
                .thenThrow(new WeatherProviderException(Reason.AUTHENTICATION, true, 0));
        when(store.startCollectionAttempt(eq(land), isNull(), any(OffsetDateTime.class))).thenReturn(11L);

        collector.refreshWeeklyForecast(GRID, land.location(), temperatures.location(), NOW, true);
        collector.refreshWeeklyForecast(GRID, land.location(), temperatures.location(), NOW.plusMinutes(1), true);

        verify(provider).fetchWeatherData(land);
        verify(provider, times(2)).fetchWeatherData(temperatures);
        verify(provider, times(2)).fetchWeatherData(shortRange);
        verify(store).finishCollectionAttempt(eq(11L), eq("FAILURE"), eq("AUTHENTICATION"), any(OffsetDateTime.class));
        verify(midStore).finish(any(), isNull(), any(), eq("AUTHENTICATION"),
                org.mockito.ArgumentMatchers.anyLong(), eq(true));
    }

    @Test
    void midRangeBatchSharesCollectionButDoesNotRecordInteractiveMetrics() {
        var midStore = mock(MidRangeStore.class);
        collector.setMidRangeStore(midStore);
        var request = new Request(WeatherSource.MID_TEMP, "site", MIDNIGHT.minusHours(6));
        var claim = new MidRangeStore.Claim(request, UUID.randomUUID());
        when(midStore.claim(eq(request), any(), eq(true), anyInt(), anyInt())).thenReturn(Optional.of(claim));
        when(provider.fetchWeatherData(request)).thenReturn(EMPTY);
        when(midStore.finish(eq(claim), eq(EMPTY), any(), eq(""), org.mockito.ArgumentMatchers.anyLong(), eq(false)))
                .thenReturn(true);

        collector.collectMidRangeBatch(request, NOW);

        verify(provider).fetchWeatherData(request);
        verify(midStore).finish(eq(claim), eq(EMPTY), any(), eq(""), org.mockito.ArgumentMatchers.anyLong(), eq(false));
        verify(store, never()).startCollectionAttempt(eq(request), any(), any());
    }

    @Test
    void coldMidRangeTimeoutKeepsShortRetryInSharedLease() {
        allowReservations();
        var midStore = mock(MidRangeStore.class);
        collector.setMidRangeStore(midStore);
        var request = new Request(WeatherSource.MID_TEMP, "site", MIDNIGHT.minusHours(6));
        var claim = new MidRangeStore.Claim(request, UUID.randomUUID());
        when(midStore.claim(eq(request), any(), eq(false), anyInt(), anyInt())).thenReturn(Optional.of(claim));
        when(provider.fetchWeatherData(any())).thenReturn(EMPTY);
        when(provider.fetchWeatherData(request)).thenThrow(new WeatherProviderException(Reason.TIMEOUT, false, 300));

        collector.refreshWeeklyForecast(GRID, null, request.location(), NOW, true);

        verify(midStore).finish(eq(claim), isNull(), any(), eq("TIMEOUT"), eq(7L), eq(false));
    }

    @Test
    void temporaryProviderOutageRespectsRetryDelayAcrossLocations() {
        allowReservations();
        var busan = new Request(WeatherSource.SUN, "35.0,129.0", MIDNIGHT);
        when(provider.fetchWeatherData(SUN_REQUEST)).thenThrow(new WeatherProviderException(Reason.UNAVAILABLE,
                true, 600));
        when(provider.fetchWeatherData(busan)).thenReturn(EMPTY);

        collector.refreshTimelineSun(SUN, MIDNIGHT, NOW);
        collector.refreshTimelineSun(busan.location(), MIDNIGHT, NOW.plusMinutes(9));
        collector.refreshTimelineSun(busan.location(), MIDNIGHT, NOW.plusMinutes(10));

        verify(provider).fetchWeatherData(busan);
        verify(store).recordCollectionAttempt(SUN_REQUEST.key(), NOW, NOW.plusMinutes(10), false);
        verify(store).recordCollectionAttempt(busan.key(), NOW.plusMinutes(10), NOW.plusMinutes(15), false);
    }

    @Test
    void storesPartialForecastAndCapsRecheckTimeForCompleteUltraForecast() {
        allowReservations();
        var shortRequest = new Request(WeatherSource.SHORT, GRID, MIDNIGHT.minusHours(1));
        var ultraRequest = new Request(WeatherSource.ULTRA, GRID, MIDNIGHT.minusMinutes(30));
        var sky = new WeatherDatum(WeatherSource.SHORT, GRID, WeatherField.SKY, MIDNIGHT, shortRequest.release(),
                "clear");
        var temperature = new WeatherDatum(WeatherSource.ULTRA, GRID, WeatherField.TEMPERATURE, MIDNIGHT,
                ultraRequest.release(), 7.0);
        when(store.startCollectionAttempt(eq(shortRequest), isNull(), any(OffsetDateTime.class))).thenReturn(51L);
        when(store.startCollectionAttempt(eq(ultraRequest), isNull(), any(OffsetDateTime.class))).thenReturn(52L);
        when(provider.fetchWeatherData(shortRequest)).thenReturn(new Result(List.of(sky), false));
        when(provider.fetchWeatherData(ultraRequest)).thenReturn(new Result(List.of(temperature), true));

        collector.refreshTimelineForecast(GRID, NOW, false);

        verify(store).finishCollectionAttempt(eq(51L), eq("PARTIAL"), isNull(), any(OffsetDateTime.class));
        verify(store).finishCollectionAttempt(eq(52L), eq("SUCCESS"), isNull(), any(OffsetDateTime.class));
        verify(store).saveWeatherData(eq(List.of(sky)), any(OffsetDateTime.class));
        verify(store).recordCollectionAttempt(shortRequest.key(), NOW, NOW.plusMinutes(5), false);
        verify(store).recordCollectionAttempt(ultraRequest.key(), NOW, NOW.plusMinutes(10), true);
    }

    @Test
    void propagatesUnexpectedProviderFailureWithRetainedCauseAndRecordsInternalError() {
        allowReservations();
        var cause = new IllegalStateException("unexpected provider problem");
        when(store.startCollectionAttempt(eq(SUN_REQUEST), isNull(), any(OffsetDateTime.class))).thenReturn(17L);
        when(provider.fetchWeatherData(SUN_REQUEST)).thenThrow(cause);

        assertThatExceptionOfType(WeatherCollectionException.class)
                .isThrownBy(() -> collector.refreshTimelineSun(SUN, MIDNIGHT, NOW))
                .withCause(cause)
                .satisfies(error -> assertThat(error.code()).isEqualTo(ErrorCode.INTERNAL_ERROR));

        verify(store).finishCollectionAttempt(eq(17L), eq("FAILURE"), eq("INTERNAL_ERROR"), any(OffsetDateTime.class));
        verify(store, never()).saveWeatherData(any(), any());
    }

    @Test
    void coldTimeoutSchedulesOneRetryAndReportsItsDelayForTheAffectedLocation() {
        allowReservations();
        var completedRetry = new CountDownLatch(1);
        when(store.startCollectionAttempt(eq(SUN_REQUEST), isNull(), any(OffsetDateTime.class))).thenReturn(41L);
        when(store.startCollectionAttempt(eq(SUN_REQUEST), eq(41L), any(OffsetDateTime.class))).thenReturn(42L);
        var attempts = new AtomicInteger();
        when(provider.fetchWeatherData(SUN_REQUEST)).thenAnswer(invocation -> {
            if (attempts.incrementAndGet() == 1) {
                throw new WeatherProviderException(Reason.TIMEOUT, false, 0);
            }
            return EMPTY;
        });
        doAnswer(invocation -> {
            completedRetry.countDown();
            return null;
        }).when(store).finishCollectionAttempt(eq(42L), eq("FAILURE"), eq("NO_DATA"), any(OffsetDateTime.class));

        assertThat(collector.collectRequiredWeatherData(SUN_ONLY, NOW.toLocalDate(), NOW, List.of())).isEmpty();
        assertThat(collector.retryAfterSeconds(Set.of(SUN))).isBetween(1L, 10L);
        assertThat(collector.retryAfterSeconds(Set.of("35.0,129.0"))).isNull();
        collector.refreshTimelineSun(SUN, MIDNIGHT, NOW);
        assertThat(attempts).hasValue(1);

        waitFor(completedRetry);
        assertThat(attempts).hasValue(2);
        verify(store).finishCollectionAttempt(eq(41L), eq("FAILURE"), eq("TIMEOUT"), any(OffsetDateTime.class));
        verify(store).startCollectionAttempt(eq(SUN_REQUEST), eq(41L), any(OffsetDateTime.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentReadersShareTheActiveCollectionAndItsOutcome(boolean fails) throws Exception {
        allowReservations();
        var fetching = new CountDownLatch(1);
        var enteredSecondLookup = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var lookups = new AtomicInteger();
        var failure = new IllegalStateException("provider problem during shared collection");
        when(store.findNextAttemptTime(SUN_REQUEST.key())).thenAnswer(invocation -> {
            if (lookups.incrementAndGet() == 3) {
                enteredSecondLookup.countDown();
            }
            return null;
        });
        when(provider.fetchWeatherData(SUN_REQUEST)).thenAnswer(invocation -> {
            fetching.countDown();
            waitFor(release);
            if (fails) {
                throw failure;
            }
            return EMPTY;
        });

        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = callers.submit(() -> collector.refreshTimelineSun(SUN, MIDNIGHT, NOW));
            try {
                waitFor(fetching);
                var second = callers.submit(() -> collector.refreshTimelineSun(SUN, MIDNIGHT, NOW));
                waitFor(enteredSecondLookup);

                assertThatExceptionOfType(TimeoutException.class)
                        .isThrownBy(() -> second.get(100, TimeUnit.MILLISECONDS));
                verify(store, times(1)).tryReserveProviderCall("kasi", NOW.toLocalDate(), 10000);

                release.countDown();
                if (fails) {
                    assertThatExceptionOfType(ExecutionException.class)
                            .isThrownBy(() -> first.get(2, TimeUnit.SECONDS))
                            .havingRootCause().isSameAs(failure);
                    assertThatExceptionOfType(ExecutionException.class)
                            .isThrownBy(() -> second.get(2, TimeUnit.SECONDS))
                            .havingRootCause().isSameAs(failure);
                } else {
                    first.get(2, TimeUnit.SECONDS);
                    second.get(2, TimeUnit.SECONDS);
                }
            } finally {
                release.countDown();
            }
        }
        verify(provider).fetchWeatherData(SUN_REQUEST);
    }

    @Test
    void airQualityCollectionUsesItsOwnQuotaAndPublicationTime() {
        allowReservations();
        var region = new WeatherRegion("seoul", "서울", true, null, null, "중구", "중구");
        var air = new Request(WeatherSource.AIR, "중구", MIDNIGHT);
        var reading = new PollutantReading(16.0, "good", MIDNIGHT.minusHours(1), MIDNIGHT);
        var particulate = new WeatherDatum(WeatherSource.AIR, "중구", WeatherField.PM10, MIDNIGHT, MIDNIGHT, reading);
        when(provider.fetchWeatherData(air)).thenReturn(new Result(List.of(particulate), true));

        assertThat(collector.collectRequiredWeatherData(region, NOW.toLocalDate(), NOW, List.of()))
                .containsExactly(particulate);

        verify(store).tryReserveProviderCall("air", NOW.toLocalDate(), 500);
        verify(store).recordCollectionAttempt(air.key(), NOW, MIDNIGHT.plusHours(1).plusMinutes(20), true);
        verify(provider).fetchWeatherData(air);
    }

    @Test
    void clearsPendingRetryWhenPersistingTheTimeoutScheduleFails() {
        allowReservations();
        var failure = new IllegalStateException("failed to persist retry");
        when(provider.fetchWeatherData(SUN_REQUEST))
                .thenThrow(new WeatherProviderException(Reason.TIMEOUT, false, 0))
                .thenReturn(EMPTY);
        doThrow(failure).doNothing().when(store)
                .recordCollectionAttempt(eq(SUN_REQUEST.key()), any(OffsetDateTime.class),
                        any(OffsetDateTime.class), eq(false));

        assertThatExceptionOfType(WeatherCollectionException.class)
                .isThrownBy(() -> collector.collectRequiredWeatherData(SUN_ONLY, NOW.toLocalDate(), NOW, List.of()))
                .withCause(failure);
        assertThat(collector.retryAfterSeconds(Set.of(SUN))).isNull();

        collector.refreshTimelineSun(SUN, MIDNIGHT, NOW);
        verify(provider, times(2)).fetchWeatherData(SUN_REQUEST);
    }

    @Test
    void skipsProviderCallWhenWorkerIsInterruptedBeforeAcquiringPermit() {
        when(store.findNextAttemptTime(SUN_REQUEST.key())).thenAnswer(invocation -> {
            Thread.currentThread().interrupt();
            return null;
        });

        collector.refreshTimelineSun(SUN, MIDNIGHT, NOW);

        verify(store).findNextAttemptTime(SUN_REQUEST.key());
        verify(store, never()).tryReserveProviderCall(anyString(), any(), anyInt());
        verifyNoInteractions(provider);
    }

    @Test
    void interruptsOutstandingProviderCallWhenRequestingThreadIsCancelled() throws Exception {
        allowReservations();
        var providerStarted = new CountDownLatch(1);
        var providerInterrupted = new CountDownLatch(1);
        var holdProvider = new CountDownLatch(1);
        var callerCompleted = new CountDownLatch(1);
        var callerInterruptPreserved = new AtomicBoolean();
        when(provider.fetchWeatherData(SUN_REQUEST)).thenAnswer(invocation -> {
            providerStarted.countDown();
            try {
                holdProvider.await();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                providerInterrupted.countDown();
            }
            return EMPTY;
        });

        var caller = Thread.startVirtualThread(() -> {
            collector.refreshTimelineSun(SUN, MIDNIGHT, NOW);
            callerInterruptPreserved.set(Thread.currentThread().isInterrupted());
            callerCompleted.countDown();
        });
        try {
            waitFor(providerStarted);
            caller.interrupt();
            waitFor(callerCompleted);
            waitFor(providerInterrupted);
            assertThat(callerInterruptPreserved).isTrue();
        } finally {
            holdProvider.countDown();
            caller.join(TimeUnit.SECONDS.toMillis(6));
        }
    }

    @Test
    void rechecksProviderAvailabilityAfterTheInitialCooldownLookup() throws Exception {
        allowReservations();
        var busan = new Request(WeatherSource.SUN, "35.0,129.0", MIDNIGHT);
        var busanLookedUp = new CountDownLatch(1);
        var resumeBusan = new CountDownLatch(1);
        when(store.findNextAttemptTime(busan.key())).thenAnswer(invocation -> {
            busanLookedUp.countDown();
            waitFor(resumeBusan);
            return null;
        });
        when(provider.fetchWeatherData(SUN_REQUEST))
                .thenThrow(new WeatherProviderException(Reason.UNAVAILABLE, true, 300));

        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var refreshingBusan = callers.submit(() -> collector.refreshTimelineSun(busan.location(), MIDNIGHT, NOW));
            try {
                waitFor(busanLookedUp);
                collector.refreshTimelineSun(SUN, MIDNIGHT, NOW);
                resumeBusan.countDown();
                refreshingBusan.get(2, TimeUnit.SECONDS);
            } finally {
                resumeBusan.countDown();
            }
        }

        verify(provider).fetchWeatherData(SUN_REQUEST);
        verify(provider, never()).fetchWeatherData(busan);
        verify(store).tryReserveProviderCall("kasi", NOW.toLocalDate(), 10000);
    }

    private void allowReservations() {
        when(store.tryReserveProviderCall(anyString(), any(), anyInt())).thenReturn(true);
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted before collection reached the expected state", exception);
        }
    }
}
