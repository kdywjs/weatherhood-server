package com.weatherhood.common.metrics;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 날씨 조회 요청의 최종 상태를 응답 시각·경로별로 기록하고 한국 날짜 집계를 갱신한다. */
@Component
public class WeatherApiMetricsFilter extends OncePerRequestFilter {
    private static final Logger LOG = LoggerFactory.getLogger(WeatherApiMetricsFilter.class);
    private static final Set<String> ENDPOINTS = Set.of("/api/v1/weather/today", "/api/v1/weather/weekly",
            "/api/v1/weather/timeline");
    private final JdbcClient jdbc;

    /**
     * 응답 집계 필터를 구성한다.
     * @param jdbc 집계 저장용 연결
     */
    public WeatherApiMetricsFilter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"GET".equals(request.getMethod()) || !ENDPOINTS.contains(request.getServletPath());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        boolean completed = false;
        try {
            chain.doFilter(request, response);
            completed = true;
        } finally {
            if (completed || response.isCommitted()) {
                recordResponse(request.getServletPath(), response.getStatus(), OffsetDateTime.now(ZoneOffset.UTC));
            } else {
                LOG.warn("Weather API response status unknown endpoint={}", request.getServletPath());
            }
        }
    }

    private void recordResponse(String endpoint, int status, OffsetDateTime responseTime) {
        try {
            jdbc.sql("""
                    with response_event as (
                        insert into weather_api_response_event(response_at, endpoint, status)
                        values (?, ?, ?)
                        returning response_at, endpoint, status
                    )
                    insert into weather_api_response_count(day, endpoint, status, requests)
                    select (response_at at time zone 'Asia/Seoul')::date, endpoint, status, 1 from response_event
                    on conflict(day, endpoint, status) do update set requests=weather_api_response_count.requests+1
                    """).param(responseTime).param(endpoint).param(status).update();
        } catch (DataAccessException exception) {
            LOG.warn("Weather API response count unavailable endpoint={} status={}", endpoint, status);
        }
    }
}
