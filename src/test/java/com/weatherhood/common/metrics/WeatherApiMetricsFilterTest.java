package com.weatherhood.common.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import jakarta.servlet.ServletException;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 날씨 GET의 응답 경로와 최종 상태가 별도 계측 기록기에 전달되는지 검증한다. */
class WeatherApiMetricsFilterTest {
    private static final String TODAY = "/api/v1/weather/today";
    private final WeatherApiMetricsWriter writer = mock(WeatherApiMetricsWriter.class);
    private final WeatherApiMetricsFilter filter = new WeatherApiMetricsFilter(writer);

    @ParameterizedTest
    @ValueSource(strings = {TODAY, "/api/v1/weather/weekly", "/api/v1/weather/timeline"})
    void enqueuesFinalWeatherResponseStatusByEndpoint(String path) throws Exception {
        var response = new MockHttpServletResponse();

        filter.doFilter(request("GET", path), response, (incoming, outgoing) -> response.setStatus(503));

        verify(writer).enqueueResponse(eq(path), eq(503), any(OffsetDateTime.class));
    }

    @ParameterizedTest
    @CsvSource({"POST, /api/v1/weather/today", "GET, /api/v1/regions"})
    void skipsOtherMethodsAndNonWeatherEndpoints(String method, String path) throws Exception {
        var response = new MockHttpServletResponse();

        filter.doFilter(request(method, path), response, (incoming, outgoing) -> response.setStatus(204));

        assertThat(response.getStatus()).isEqualTo(204);
        verifyNoInteractions(writer);
    }

    @Test
    void marksUnhandledUncommittedStatusUnknownAndPreservesTheException() {
        var error = new ServletException("downstream handler failed");

        assertThatThrownBy(() -> filter.doFilter(request("GET", TODAY), new MockHttpServletResponse(),
                (request, response) -> {
                    throw error;
                })).isSameAs(error);

        verify(writer).markUnknownStatus(eq(TODAY), any(OffsetDateTime.class));
    }

    @Test
    void enqueuesCommittedStatusEvenIfTheChainThrows() {
        var response = new MockHttpServletResponse();
        var error = new ServletException("error after commit");

        assertThatThrownBy(() -> filter.doFilter(request("GET", TODAY), response, (incoming, outgoing) -> {
            response.setStatus(503);
            response.flushBuffer();
            throw error;
        })).isSameAs(error);

        verify(writer).enqueueResponse(eq(TODAY), eq(503), any(OffsetDateTime.class));
    }

    private MockHttpServletRequest request(String method, String path) {
        var request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        return request;
    }
}
