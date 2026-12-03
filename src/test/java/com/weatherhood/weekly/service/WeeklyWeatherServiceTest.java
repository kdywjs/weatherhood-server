package com.weatherhood.weekly.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import com.weatherhood.today.dto.RegionResponse;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.entity.WeatherRegion;
import com.weatherhood.today.repository.WeatherRegionRepository;
import com.weatherhood.today.repository.WeatherStore;
import com.weatherhood.today.service.WeatherCollector;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** 저장소와 수집기 대역으로 주간 단기·중기 조합, 캐시 갱신과 실패 응답을 검증한다. */
class WeeklyWeatherServiceTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-29T10:30:00+09:00");
    private static final OffsetDateTime START = OffsetDateTime.parse("2026-11-29T00:00:00+09:00");
    private static final String GRID = "62,123";
    private static final String LAND = "11B00000";
    private static final String TEMP = "11B20605";

    private final WeatherRegionRepository regions = mock(WeatherRegionRepository.class);
    private final WeatherCollector collector = mock(WeatherCollector.class);
    private final WeatherStore store = mock(WeatherStore.class);
    private final WeeklyWeatherService service =
            new WeeklyWeatherService(regions, collector, store, Clock.fixed(NOW.toInstant(), ZoneOffset.UTC));

    @Test
    void rejectsMissingAndUnsupportedRegionsWithoutReadingForecasts() {
        when(regions.findById("unsupported"))
                .thenReturn(Optional.of(new WeatherRegion("unsupported", "미지원", false, 62, 123, null, null)));
        when(regions.findById("unmapped"))
                .thenReturn(Optional.of(new WeatherRegion("unmapped", "격자 없음", true, null, null, null, null)));

        assertThatThrownBy(() -> service.findWeeklyWeather("absent")).isInstanceOfSatisfying(ApplicationException.class,
                exception -> assertThat(exception.code()).isEqualTo(ErrorCode.REGION_NOT_FOUND));
        for (String id : List.of("unsupported", "unmapped")) {
            assertThatThrownBy(() -> service.findWeeklyWeather(id)).isInstanceOfSatisfying(ApplicationException.class,
                    exception -> assertThat(exception.code()).isEqualTo(ErrorCode.UNSUPPORTED_REGION));
        }
        verifyNoInteractions(store, collector);
    }

    @Test
    void servesCacheAndRefreshesInBackgroundWithOlderTargetedForecastsWhileIgnoringFutureIssues() {
        configureRegionWithMidRangeCodes();
        var nextDay = START.plusDays(1);
        when(store.findWeeklyForecast(GRID, START, START.plusDays(7))).thenReturn(List.of(
                forecast(WeatherField.MIN, START, START.minusHours(1), 5.0),
                forecast(WeatherField.MAX, START, START.minusHours(2), 10.0),
                forecast(WeatherField.MAX, START, NOW.plusMinutes(1), 99.0),
                forecast(WeatherField.MIN, nextDay, NOW.minusHours(13), -1.0),
                forecast(WeatherField.MAX, nextDay, NOW.minusHours(12), 13.0),
                forecast(WeatherField.SKY, START.plusHours(9), NOW.minusHours(2), "clear")
        ));
        doAnswer(call -> {
            call.<Runnable>getArgument(1).run();
            return null;
        }).when(collector).refreshInBackground(anyString(), any(Runnable.class));

        var response = service.findWeeklyWeather("region");

        assertThat(response.timezone()).isEqualTo("Asia/Seoul");
        assertThat(response.region()).isEqualTo(new RegionResponse("region", "삼평동"));
        assertThat(response.daily()).hasSize(2);
        var today = response.daily().getFirst();
        assertThat(today.date()).isEqualTo(START.toLocalDate());
        assertThat(today.temperatureMinC()).isEqualTo(5.0);
        assertThat(today.temperatureMaxC()).isEqualTo(10);
        assertThat(today.morning().sky()).isEqualTo("clear");
        var tomorrow = response.daily().getLast();
        assertThat(tomorrow.temperatureMinC()).isEqualTo(-1);
        assertThat(tomorrow.temperatureMaxC()).isEqualTo(13.0);
        verify(collector).refreshInBackground(eq(
                "weekly:" + GRID + ":" + LAND + ":" + TEMP + ":" + START), any(Runnable.class));
        verify(collector).refreshWeeklyForecast(GRID, LAND, TEMP, NOW, false);
    }

    @Test
    void collectsSynchronouslyOnCacheMissThenReturnsMidRangeForecastFromStore() {
        configureRegionWithMidRangeCodes();
        var target = START.plusDays(4);
        var mid = new WeatherDatum(WeatherSource.MID_TEMP, TEMP, WeatherField.MAX, target, NOW, 17.0);
        when(store.findMidRangeForecast(LAND, TEMP, START, START.plusDays(7), NOW))
                .thenReturn(List.of()).thenReturn(List.of(mid));

        var response = service.findWeeklyWeather("region");

        assertThat(response.daily()).singleElement().satisfies(day -> {
            assertThat(day.date()).isEqualTo(target.toLocalDate());
            assertThat(day.temperatureMaxC()).isEqualTo(17.0);
            assertThat(day.morning()).isNull();
            assertThat(day.afternoon()).isNull();
        });
        var calls = inOrder(store, collector);
        calls.verify(store).findMidRangeForecast(LAND, TEMP, START, START.plusDays(7), NOW);
        calls.verify(collector).refreshWeeklyForecast(GRID, LAND, TEMP, NOW, true);
        calls.verify(store).findMidRangeForecast(LAND, TEMP, START, START.plusDays(7), NOW);
        verify(collector, never()).refreshInBackground(anyString(), any(Runnable.class));
    }

    @Test
    void reportsProviderRetryDelayForAllApplicableLocationsWhenForecastIsStillEmpty() {
        configureRegionWithMidRangeCodes();
        when(collector.retryAfterSeconds(Set.of(GRID, LAND, TEMP))).thenReturn(35L);

        assertThatThrownBy(() -> service.findWeeklyWeather("region")).isInstanceOfSatisfying(ApplicationException.class,
                exception -> {
                    assertThat(exception.code()).isEqualTo(ErrorCode.WEEKLY_WEATHER_UNAVAILABLE);
                    assertThat(exception.retryAfterSeconds()).isEqualTo(35L);
                });
    }

    @Test
    void toleratesUnconfiguredMidRangeLocationsAndUsesGridForRetryDelay() {
        when(regions.findById("region"))
                .thenReturn(Optional.of(new WeatherRegion("region", "삼평동", true, 62, 123, null, null)));

        assertThatThrownBy(() -> service.findWeeklyWeather("region")).isInstanceOfSatisfying(ApplicationException.class,
                exception -> assertThat(exception.code()).isEqualTo(ErrorCode.WEEKLY_WEATHER_UNAVAILABLE));

        verify(collector).refreshWeeklyForecast(GRID, null, null, NOW, true);
        verify(collector).retryAfterSeconds(Set.of(GRID));
    }

    private void configureRegionWithMidRangeCodes() {
        var region = new WeatherRegion("region", "삼평동", true, 62, 123, null, null);
        ReflectionTestUtils.setField(region, "midLandCode", LAND);
        ReflectionTestUtils.setField(region, "midTemperatureCode", TEMP);
        when(regions.findById("region")).thenReturn(Optional.of(region));
    }

    private WeatherDatum forecast(WeatherField field, OffsetDateTime target, OffsetDateTime issue, Object value) {
        return new WeatherDatum(WeatherSource.SHORT, GRID, field, target, issue, value);
    }
}
