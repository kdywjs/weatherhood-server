package com.weatherhood.common.metrics;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 날씨 조회 요청의 최종 상태를 응답 시각·경로별로 기록하고 한국 날짜 집계를 갱신한다. */
@Component
public class WeatherApiMetricsFilter extends OncePerRequestFilter {
    private static final Set<String> ENDPOINTS = Set.of("/api/v1/weather/today", "/api/v1/weather/weekly",
            "/api/v1/weather/timeline");
    private final WeatherApiMetricsWriter writer;

    /**
     * 응답 집계 필터를 구성한다.
     * @param writer 완료 응답 계측 기록기
     */
    public WeatherApiMetricsFilter(WeatherApiMetricsWriter writer) {
        this.writer = writer;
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
            var responseAt = OffsetDateTime.now(ZoneOffset.UTC);
            if (completed || response.isCommitted()) {
                writer.enqueueResponse(request.getServletPath(), response.getStatus(), responseAt);
            } else {
                writer.markUnknownStatus(request.getServletPath(), responseAt);
            }
        }
    }
}
