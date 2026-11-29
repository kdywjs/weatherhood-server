package com.weatherhood.common.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.servlet.ServletException;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 모의 HTTP 요청과 JDBC 대역으로 날씨 응답 집계와 집계 실패 격리를 검증한다. */
class WeatherApiMetricsFilterTest {
    private static final String TODAY = "/api/v1/weather/today";
    private final JdbcClient jdbc = mock(JdbcClient.class);
    private final JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class);
    private final WeatherApiMetricsFilter filter = new WeatherApiMetricsFilter(jdbc);

    @ParameterizedTest
    @ValueSource(strings = {TODAY, "/api/v1/weather/weekly", "/api/v1/weather/timeline"})
    void countsFinalWeatherResponseStatusByEndpointAndKoreanDate(String path) throws Exception {
        configureInsert(path, 503);

        filter.doFilter(request("GET", path), new MockHttpServletResponse(), (request, response) ->
                ((MockHttpServletResponse) response).setStatus(503));

        assertCounterWrite(path, 503);
    }

    @ParameterizedTest
    @CsvSource({"POST, /api/v1/weather/today", "GET, /api/v1/regions"})
    void skipsOtherMethodsAndNonWeatherEndpoints(String method, String path) throws Exception {
        var response = new MockHttpServletResponse();

        filter.doFilter(request(method, path), response, (incoming, outgoing) -> response.setStatus(204));

        assertThat(response.getStatus()).isEqualTo(204);
        verifyNoInteractions(jdbc);
    }

    @Test
    void skipsUnhandledUncommittedStatusAndPreservesTheException() {
        var error = new ServletException("downstream handler failed");

        assertThatThrownBy(() -> filter.doFilter(request("GET", TODAY), new MockHttpServletResponse(),
                (request, response) -> {
                    throw error;
                })).isSameAs(error);

        verifyNoInteractions(jdbc);
    }

    @Test
    void countsCommittedStatusEvenIfTheChainThrows() {
        configureInsert(TODAY, 503);
        var response = new MockHttpServletResponse();
        var error = new ServletException("error after commit");

        assertThatThrownBy(() -> filter.doFilter(request("GET", TODAY), response, (incoming, outgoing) -> {
            response.setStatus(503);
            response.flushBuffer();
            throw error;
        })).isSameAs(error);

        assertCounterWrite(TODAY, 503);
    }

    @Test
    void jdbcFailureDoesNotChangeTheWeatherResponse() throws Exception {
        configureInsert(TODAY, 200);
        when(statement.update()).thenThrow(new DataAccessResourceFailureException("database unavailable"));
        var response = new MockHttpServletResponse();

        filter.doFilter(request("GET", TODAY), response, (incoming, outgoing) -> response.getWriter().write("weather"));

        assertCounterWrite(TODAY, 200);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).isEqualTo("weather");
    }

    private void configureInsert(String path, int status) {
        when(jdbc.sql(anyString())).thenReturn(statement);
        when(statement.param(any(OffsetDateTime.class))).thenReturn(statement);
        when(statement.param(path)).thenReturn(statement);
        when(statement.param(status)).thenReturn(statement);
    }

    private void assertCounterWrite(String path, int status) {
        var sql = ArgumentCaptor.forClass(String.class);
        var calls = inOrder(jdbc, statement);
        calls.verify(jdbc).sql(sql.capture());
        calls.verify(statement).param(any(OffsetDateTime.class));
        calls.verify(statement).param(path);
        calls.verify(statement).param(status);
        calls.verify(statement).update();
        assertThat(sql.getValue()).contains("weather_api_response_event", "at time zone 'Asia/Seoul'",
                "on conflict(day, endpoint, status)",
                "requests=weather_api_response_count.requests+1");
    }

    private MockHttpServletRequest request(String method, String path) {
        var request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        return request;
    }
}
