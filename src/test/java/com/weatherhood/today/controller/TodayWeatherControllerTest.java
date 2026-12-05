package com.weatherhood.today.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import com.weatherhood.today.dto.CurrentWeather;
import com.weatherhood.today.dto.DailyWeather;
import com.weatherhood.today.dto.HourlyWeather;
import com.weatherhood.today.dto.RegionResponse;
import com.weatherhood.today.dto.TodayWeatherData;
import com.weatherhood.today.service.TodayWeatherService;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/** 서비스 대역으로 오늘 날씨와 선택 날짜 타임라인의 쿼리 검증과 응답을 확인한다. */
class TodayWeatherControllerTest {
    private static final String REGION_ID = "seoul-jongno";
    private static final String DATE_TEXT = "2026-11-15";
    private static final LocalDate DATE = LocalDate.parse(DATE_TEXT);
    private static final String TIMEZONE = "Asia/Seoul";

    private final TodayWeatherService weather = mock(TodayWeatherService.class);
    private final TodayWeatherController controller = new TodayWeatherController(weather);
    private final RegionResponse region = new RegionResponse(REGION_ID, "서울 종로구");
    private final DailyWeather daily = new DailyWeather(2.0, 10.0, null, null);

    @Test
    void returnsTodayWeatherAndPreservesMissingHoursInAnImmutableSnapshot() {
        var hourly = new LinkedHashMap<String, HourlyWeather>();
        hourly.put("00:00", null);
        var current = new CurrentWeather(3.0, null);
        when(weather.getTodayWeather(REGION_ID)).thenReturn(
                new TodayWeatherData(region, DATE, TIMEZONE, current, daily, hourly));

        var response = controller.getTodayWeather(query(Map.of("regionId", List.of(REGION_ID))));
        var payload = response.getBody().data();
        hourly.clear();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().error()).isNull();
        assertThat(payload.region()).isEqualTo(region);
        assertThat(payload.date()).isEqualTo(DATE);
        assertThat(payload.timezone()).isEqualTo(TIMEZONE);
        assertThat(payload.current()).isEqualTo(current);
        assertThat(payload.daily()).isEqualTo(daily);
        assertThat(payload.hourly()).containsEntry("00:00", null);
        assertThatThrownBy(() -> payload.hourly().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @MethodSource("invalidTodayQueries")
    void rejectsInvalidTodayQueryBeforeLookingUpWeather(MultiValueMap<String, String> invalid) {
        assertThatThrownBy(() -> controller.getTodayWeather(invalid))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.INVALID_REQUEST));
        verifyNoInteractions(weather);
    }

    @Test
    void returnsWeatherForTheRequestedTimelineDate() {
        var hourly = Map.of("13:00", new HourlyWeather(10.0, "clear", null, null, null, null, null, null, null));
        when(weather.getTimeline(REGION_ID, DATE)).thenReturn(
                new TodayWeatherData(region, DATE, TIMEZONE, null, daily, hourly));

        var response = controller.getTimeline(timeline(List.of(REGION_ID), List.of(DATE_TEXT)));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var payload = response.getBody().data();
        assertThat(payload.region()).isEqualTo(region);
        assertThat(payload.date()).isEqualTo(DATE);
        assertThat(payload.timezone()).isEqualTo(TIMEZONE);
        assertThat(payload.daily()).isEqualTo(daily);
        assertThat(payload.hourly()).containsExactlyEntriesOf(hourly);
    }

    @ParameterizedTest
    @MethodSource("invalidTimelineQueries")
    void rejectsInvalidTimelineQueryBeforeLookingUpWeather(MultiValueMap<String, String> invalid) {
        assertThatThrownBy(() -> controller.getTimeline(invalid))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.INVALID_REQUEST));
        verifyNoInteractions(weather);
    }

    private static Stream<MultiValueMap<String, String>> invalidTodayQueries() {
        return Stream.of(query(Map.of()), query(Map.of("regionId", List.of("a", "b"))),
                query(Map.of("regionId", List.of(" "))), query(Map.of("regionId", List.of("a".repeat(129)))),
                query(Map.of("regionId", List.of(REGION_ID), "unexpected", List.of("ignored"))));
    }

    private static Stream<MultiValueMap<String, String>> invalidTimelineQueries() {
        return Stream.of(
                query(Map.of("regionId", List.of(REGION_ID))),
                query(Map.of("region", List.of(REGION_ID), "date", List.of(DATE_TEXT))),
                timeline(List.of("a", "b"), List.of(DATE_TEXT)),
                timeline(List.of(" "), List.of(DATE_TEXT)),
                timeline(List.of("a".repeat(129)), List.of(DATE_TEXT)),
                query(Map.of("regionId", List.of(REGION_ID), "day", List.of(DATE_TEXT))),
                timeline(List.of(REGION_ID), List.of(DATE_TEXT, DATE_TEXT)),
                timeline(List.of(REGION_ID), List.of("2026-11-5")),
                timeline(List.of(REGION_ID), List.of("2026-02-30")));
    }

    private static MultiValueMap<String, String> timeline(List<String> ids, List<String> dates) {
        return query(Map.of("regionId", ids, "date", dates));
    }

    private static MultiValueMap<String, String> query(Map<String, List<String>> parameters) {
        return new LinkedMultiValueMap<>(parameters);
    }
}
