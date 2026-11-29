package com.weatherhood.weekly.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import com.weatherhood.today.dto.RegionResponse;
import com.weatherhood.weekly.dto.WeeklyWeatherResponse;
import com.weatherhood.weekly.service.WeeklyWeatherService;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/** 주간 날씨 서비스 대역으로 쿼리 검증과 공통 API 응답을 확인한다. */
class WeeklyWeatherControllerTest {
    private final WeeklyWeatherService service = mock(WeeklyWeatherService.class);
    private final WeeklyWeatherController controller = new WeeklyWeatherController(service);

    @Test
    void returnsWeeklyForecastInTheStandardEnvelope() {
        var weather = new WeeklyWeatherResponse(new RegionResponse("r1", "삼평동"), "Asia/Seoul",
                List.of(new WeeklyWeatherResponse.Day(LocalDate.of(2026, 11, 29), 2.0, 8.0, null, null)));
        when(service.findWeeklyWeather("r1")).thenReturn(weather);

        var response = controller.findWeeklyWeather(query(Map.of("regionId", List.of("r1"))));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().data()).isEqualTo(weather);
        assertThat(response.getBody().error()).isNull();
    }

    @ParameterizedTest
    @MethodSource("invalidQueries")
    void rejectsMissingDuplicateBlankOversizedAndUnexpectedQueryParameters(MultiValueMap<String, String> query) {
        assertThatThrownBy(() -> controller.findWeeklyWeather(query)).isInstanceOfSatisfying(ApplicationException.class,
                exception -> assertThat(exception.code()).isEqualTo(ErrorCode.INVALID_REQUEST));

        verifyNoInteractions(service);
    }

    private static Stream<MultiValueMap<String, String>> invalidQueries() {
        return Stream.of(
                query(Map.of()),
                query(Map.of("date", List.of("2026-11-29"))),
                query(Map.of("regionId", List.of("r1", "r2"))),
                query(Map.of("regionId", List.of(" "))),
                query(Map.of("regionId", List.of("r".repeat(129)))),
                query(Map.of("regionId", List.of("r1"), "date", List.of("2026-11-29"))));
    }

    private static MultiValueMap<String, String> query(Map<String, List<String>> params) {
        return new LinkedMultiValueMap<>(params);
    }
}
