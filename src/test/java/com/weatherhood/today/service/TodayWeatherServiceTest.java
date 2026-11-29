package com.weatherhood.today.service;

import static com.weatherhood.today.service.WeatherSchedule.KST;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import com.weatherhood.today.dto.DailyWeather;
import com.weatherhood.today.dto.PollutantReading;
import com.weatherhood.today.dto.SunEvent;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.entity.WeatherRegion;
import com.weatherhood.today.repository.WeatherRegionRepository;
import com.weatherhood.today.repository.WeatherStore;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/** 저장소와 수집기 대역으로 오늘·선택 날짜 캐시 응답, 갱신과 오류를 검증한다. */
class TodayWeatherServiceTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-29T00:30:00+09:00");
    private static final LocalDate TODAY = NOW.toLocalDate();
    private static final OffsetDateTime START = TODAY.atStartOfDay(KST).toOffsetDateTime();
    private static final OffsetDateTime TOMORROW = START.plusDays(1);
    private static final String GRID = "60,127";
    private static final String PM10 = "중구";
    private static final String PM25 = "마포구";
    private static final String SUN = "37.5,127.0";
    private static final Set<String> LOCATIONS = Set.of(GRID, PM10, PM25, SUN);

    private final WeatherRegion region = new WeatherRegion("seoul", "서울", true, 60, 127, PM10, PM25,
            37.5, 127.0);
    private final WeatherRegionRepository regions = mock(WeatherRegionRepository.class);
    private final WeatherStore store = mock(WeatherStore.class);
    private final WeatherCollector collector = mock(WeatherCollector.class);
    private final TodayWeatherService service = new TodayWeatherService(regions, store, collector,
            Clock.fixed(NOW.toInstant(), ZoneOffset.UTC));

    @Test
    void rejectsUnknownRegionBeforeReadingWeather() {
        assertThatExceptionOfType(ApplicationException.class)
                .isThrownBy(() -> service.getTodayWeather("missing"))
                .satisfies(error -> assertThat(error.code()).isEqualTo(ErrorCode.REGION_NOT_FOUND));
        verifyNoInteractions(store, collector);
    }

    @Test
    void rejectsDisabledRegionBeforeReadingWeather() {
        when(regions.findById("disabled")).thenReturn(Optional.of(
                new WeatherRegion("disabled", "미지원", false, null, null, null, null)));

        assertThatExceptionOfType(ApplicationException.class)
                .isThrownBy(() -> service.getTodayWeather("disabled"))
                .satisfies(error -> assertThat(error.code()).isEqualTo(ErrorCode.UNSUPPORTED_REGION));
        verifyNoInteractions(store, collector);
    }

    @Test
    void usesKoreanDateAndRecentObservationWhenReturningCachedTodayWeather() {
        stubRegion();
        OffsetDateTime previousHour = START.minusHours(1);
        var observation = new WeatherDatum(WeatherSource.OBSERVATION, GRID, WeatherField.TEMPERATURE,
                previousHour, previousHour, 12.0);
        when(store.findWeatherData(LOCATIONS, START.minusHours(2), TOMORROW)).thenReturn(List.of(observation));

        var result = service.getTodayWeather("seoul");

        assertThat(result.date()).isEqualTo(TODAY);
        assertThat(result.current().temperatureC()).isEqualTo(12.0);
        assertThat(result.hourly()).hasSize(24).containsEntry("00:00", null);
        runBackgroundRefresh("today:seoul:" + TODAY);
        verify(collector).collectToday(region, TODAY, NOW, List.of(observation), false);
    }

    @Test
    void mergesNewWeatherWithAnotherRequestsUpdatedCacheDuringColdCollection() {
        stubRegion();
        var observation = new WeatherDatum(WeatherSource.OBSERVATION, GRID, WeatherField.TEMPERATURE,
                START, START, 11.0);
        var precipitation = new WeatherDatum(WeatherSource.SHORT, GRID, WeatherField.PRECIPITATION_TYPE,
                START, START.minusHours(1), "rain");
        when(store.findWeatherData(LOCATIONS, START.minusHours(2), TOMORROW))
                .thenReturn(List.of()).thenReturn(List.of(precipitation));
        when(collector.collectRequiredWeatherData(region, TODAY, NOW, List.of())).thenReturn(List.of(observation));

        var result = service.getTodayWeather("seoul");

        assertThat(result.hourly().get("00:00")).satisfies(hour -> {
            assertThat(hour.temperatureC()).isEqualTo(11.0);
            assertThat(hour.precipitationType()).isEqualTo("rain");
        });
    }

    @Test
    void reportsRetryDelayWhenTodayWeatherHasNoUsableDataAfterCollection() {
        stubRegion();
        when(collector.retryAfterSeconds(LOCATIONS)).thenReturn(8L);

        assertThatExceptionOfType(ApplicationException.class)
                .isThrownBy(() -> service.getTodayWeather("seoul"))
                .satisfies(error -> {
                    assertThat(error.code()).isEqualTo(ErrorCode.WEATHER_UNAVAILABLE);
                    assertThat(error.retryAfterSeconds()).isEqualTo(8L);
                });
    }

    @Test
    void rejectsPastKoreanDateBeforeResolvingRegion() {
        assertThatExceptionOfType(ApplicationException.class)
                .isThrownBy(() -> service.getTimeline("seoul", TODAY.minusDays(1)))
                .satisfies(error -> assertThat(error.code()).isEqualTo(ErrorCode.UNSUPPORTED_FORECAST_DATE));
        verifyNoInteractions(regions, store, collector);
    }

    @ParameterizedTest
    @MethodSource("dailyOnlyData")
    void todayTimelineAcceptsAnyDailyFieldWithoutAnHourlyForecast(WeatherDatum datum, DailyWeather expected) {
        stubRegion();
        when(store.findWeatherData(LOCATIONS, START.minusHours(2), TOMORROW)).thenReturn(List.of(datum));

        var result = service.getTimeline("seoul", TODAY);

        assertThat(result.daily()).isEqualTo(expected);
        assertThat(result.hourly().values()).containsOnlyNulls();
        runBackgroundRefresh("today:seoul:" + TODAY);
        verify(collector).collectToday(region, TODAY, NOW, List.of(datum), false);
    }

    private static Stream<Arguments> dailyOnlyData() {
        return Stream.of(
                Arguments.of(new WeatherDatum(WeatherSource.SHORT, GRID, WeatherField.MIN,
                        START.plusHours(6), START.minusHours(1), 4.0), new DailyWeather(4.0, null, null, null)),
                Arguments.of(new WeatherDatum(WeatherSource.SHORT, GRID, WeatherField.MAX,
                        START.plusHours(15), START.minusHours(1), 14.0), new DailyWeather(null, 14.0, null, null)),
                Arguments.of(sunEvent(WeatherField.SUNRISE, START, 7),
                        new DailyWeather(null, null, START.plusHours(7), null)),
                Arguments.of(sunEvent(WeatherField.SUNSET, START, 17),
                        new DailyWeather(null, null, null, START.plusHours(17))));
    }

    @Test
    void todayTimelineAcceptsAnHourlyForecastFromARegionWithOnlyAGridMapping() {
        var gridOnly = new WeatherRegion("seoul", "서울", true, 60, 127, null, null);
        when(regions.findById("seoul")).thenReturn(Optional.of(gridOnly));
        var sky = new WeatherDatum(WeatherSource.SHORT, GRID, WeatherField.SKY, START, START.minusHours(1), "clear");
        when(store.findWeatherData(Set.of(GRID), START.minusHours(2), TOMORROW)).thenReturn(List.of(sky));

        var result = service.getTimeline("seoul", TODAY);

        assertThat(result.hourly().get("00:00").sky()).isEqualTo("clear");
        assertThat(result.current().airQuality()).isNull();
        assertThat(result.daily().sunriseAt()).isNull();
        runBackgroundRefresh("today:seoul:" + TODAY);
        verify(collector).collectToday(gridOnly, TODAY, NOW, List.of(sky), false);
    }

    @Test
    void currentAirQualityRemainsAvailableWithoutAGridOrAnyTodayTimelineData() {
        var airOnly = new WeatherRegion("seoul", "서울", true, null, null, PM10, null);
        when(regions.findById("seoul")).thenReturn(Optional.of(airOnly));
        OffsetDateTime previousHour = START.minusHours(1);
        var particulate = new WeatherDatum(WeatherSource.AIR, PM10, WeatherField.PM10, previousHour, previousHour,
                new PollutantReading(14.0, "good", previousHour.minusHours(1), previousHour));
        when(store.findWeatherData(Set.of(PM10), START.minusHours(2), TOMORROW)).thenReturn(List.of(particulate));
        when(collector.retryAfterSeconds(Set.of(PM10))).thenReturn(7L);

        var today = service.getTodayWeather("seoul");

        assertThat(today.current().airQuality().pm10()).isEqualTo(particulate.value());
        assertThat(today.current().airQuality().pm25()).isNull();
        assertThat(today.hourly().values()).containsOnlyNulls();
        assertThatExceptionOfType(ApplicationException.class)
                .isThrownBy(() -> service.getTimeline("seoul", TODAY))
                .satisfies(error -> {
                    assertThat(error.code()).isEqualTo(ErrorCode.TIMELINE_UNAVAILABLE);
                    assertThat(error.retryAfterSeconds()).isEqualTo(7L);
                });
    }

    @Test
    void futureTimelineRequiresAWeatherGrid() {
        when(regions.findById("seoul")).thenReturn(Optional.of(
                new WeatherRegion("seoul", "서울", true, null, null, PM10, PM25)));

        assertThatExceptionOfType(ApplicationException.class)
                .isThrownBy(() -> service.getTimeline("seoul", TOMORROW.toLocalDate()))
                .satisfies(error -> assertThat(error.code()).isEqualTo(ErrorCode.UNSUPPORTED_REGION));
        verifyNoInteractions(store, collector);
    }

    @Test
    void futureTimelineReturnsCachedHoursWhileQueuingRefreshForForecastAndMissingSunset() {
        stubRegion();
        var sunrise = sunEvent(WeatherField.SUNRISE, TOMORROW, 7);
        when(store.findWeatherData(LOCATIONS, TOMORROW, TOMORROW.plusDays(1)))
                .thenReturn(List.of(forecast(), sunrise));

        var result = service.getTimeline("seoul", TOMORROW.toLocalDate());

        assertThat(result.hourly().get("08:00").temperatureC()).isEqualTo(9.0);
        assertThat(result.daily().sunriseAt()).isEqualTo(TOMORROW.plusHours(7));
        assertThat(result.daily().sunsetAt()).isNull();
        runBackgroundRefresh("timeline:seoul:" + TOMORROW.toLocalDate());

        verify(collector).refreshTimelineForecast(GRID, NOW, false);
        verify(collector).refreshTimelineSun(SUN, TOMORROW, NOW);
    }

    @Test
    void futureTimelineRefreshesOnlyTheForecastWhenBothSunEventsAreCached() {
        stubRegion();
        var sunrise = sunEvent(WeatherField.SUNRISE, TOMORROW, 7);
        var sunset = sunEvent(WeatherField.SUNSET, TOMORROW, 17);
        when(store.findWeatherData(LOCATIONS, TOMORROW, TOMORROW.plusDays(1)))
                .thenReturn(List.of(forecast(), sunrise, sunset));

        var result = service.getTimeline("seoul", TOMORROW.toLocalDate());

        assertThat(result.daily()).isEqualTo(new DailyWeather(null, null,
                TOMORROW.plusHours(7), TOMORROW.plusHours(17)));
        runBackgroundRefresh("timeline:seoul:" + TOMORROW.toLocalDate());
        verify(collector).refreshTimelineForecast(GRID, NOW, false);
        verify(collector, never()).refreshTimelineSun(SUN, TOMORROW, NOW);
    }

    @Test
    void coldFutureTimelineReturnsCollectedHoursWhenThereIsNoSolarLocation() {
        var gridOnly = new WeatherRegion("seoul", "서울", true, 60, 127, null, null);
        when(regions.findById("seoul")).thenReturn(Optional.of(gridOnly));
        when(store.findWeatherData(Set.of(GRID), TOMORROW, TOMORROW.plusDays(1)))
                .thenReturn(List.of()).thenReturn(List.of(forecast()));

        var result = service.getTimeline("seoul", TOMORROW.toLocalDate());

        assertThat(result.hourly().get("08:00").temperatureC()).isEqualTo(9.0);
        assertThat(result.daily().sunriseAt()).isNull();
        assertThat(result.daily().sunsetAt()).isNull();
        verify(collector).refreshTimelineForecast(GRID, NOW, true);
        verifyNoMoreInteractions(collector);
    }

    @Test
    void futureTimelineCollectsMissingSunAfterFindingNewHourlyForecast() {
        stubRegion();
        OffsetDateTime sunrise = TOMORROW.plusHours(7);
        var sunData = sunEvent(WeatherField.SUNRISE, TOMORROW, 7);
        when(store.findWeatherData(LOCATIONS, TOMORROW, TOMORROW.plusDays(1)))
                .thenReturn(List.of()).thenReturn(List.of(forecast())).thenReturn(List.of(forecast(), sunData));

        var result = service.getTimeline("seoul", TOMORROW.toLocalDate());

        assertThat(result.daily().sunriseAt()).isEqualTo(sunrise);
        assertThat(result.hourly().get("08:00").temperatureC()).isEqualTo(9.0);
        verify(collector).refreshTimelineForecast(GRID, NOW, true);
        verify(collector).refreshTimelineSun(eq(SUN), eq(TOMORROW), eq(NOW), anyLong());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void futureTimelineDistinguishesConfirmedForecastEndFromAnEmptyResponse(boolean confirmedEnd) {
        stubRegion();
        var release = WeatherSchedule.resolveLatestReleaseTime(WeatherSource.SHORT, NOW);
        when(store.endsBeforeDate(GRID, release, TOMORROW)).thenReturn(confirmedEnd);
        when(collector.retryAfterSeconds(LOCATIONS)).thenReturn(6L);

        assertThatExceptionOfType(ApplicationException.class)
                .isThrownBy(() -> service.getTimeline("seoul", TOMORROW.toLocalDate()))
                .satisfies(error -> {
                    assertThat(error.code()).isEqualTo(confirmedEnd ? ErrorCode.UNSUPPORTED_FORECAST_DATE
                            : ErrorCode.TIMELINE_UNAVAILABLE);
                    assertThat(error.retryAfterSeconds()).isEqualTo(confirmedEnd ? null : 6L);
                });
        verify(collector).refreshTimelineForecast(GRID, NOW, true);
    }

    private void stubRegion() {
        when(regions.findById("seoul")).thenReturn(Optional.of(region));
    }

    private void runBackgroundRefresh(String key) {
        var refresh = ArgumentCaptor.forClass(Runnable.class);
        verify(collector).refreshInBackground(eq(key), refresh.capture());
        refresh.getValue().run();
    }

    private static WeatherDatum sunEvent(WeatherField field, OffsetDateTime dateStart, int hour) {
        return new WeatherDatum(WeatherSource.SUN, SUN, field, dateStart, dateStart,
                new SunEvent(dateStart.plusHours(hour), "서울", 37.5, 127.0));
    }

    private WeatherDatum forecast() {
        return new WeatherDatum(WeatherSource.SHORT, GRID, WeatherField.TEMPERATURE,
                TOMORROW.plusHours(8), START.minusHours(1), 9.0);
    }
}
