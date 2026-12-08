package com.weatherhood.notification;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.weatherhood.today.entity.WeatherRegion;
import com.weatherhood.today.repository.WeatherRegionRepository;
import com.weatherhood.weekly.dto.WeeklyWeatherResponse.Day;
import com.weatherhood.weekly.service.WeeklyWeatherService;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class WeatherNotificationJobTest {
    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void sharesTomorrowForecastClaimsEachInstallationAndHandlesRetryAndInvalidTokens() throws Exception {
        var db = mock(JdbcClient.class);
        var statement = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        var forecasts = mock(WeeklyWeatherService.class);
        var regions = mock(WeatherRegionRepository.class);
        var apple = mock(ApplePushClient.class);
        var now = OffsetDateTime.parse("2026-12-08T21:05:00+09:00");
        var job = new WeatherNotificationJob(db, Clock.fixed(now.toInstant(), now.getOffset()), forecasts, regions,
                apple, new TransactionTemplate(mock(PlatformTransactionManager.class)));
        job.sendDueNotifications();
        verify(db, never()).sql(anyString());
        when(apple.available()).thenReturn(true);
        when(db.sql(anyString())).thenReturn(statement);
        var locked = mock(JdbcClient.MappedQuerySpec.class);
        when(statement.query(String.class)).thenReturn(locked);
        when(locked.optional()).thenReturn(Optional.empty(), Optional.of("active"));
        when(statement.update()).thenReturn(0, 1);
        when(statement.query(any(RowMapper.class))).thenAnswer(invocation -> {
            RowMapper<?> mapper = invocation.getArgument(0);
            var rs = mock(ResultSet.class);
            when(rs.getString(1)).thenReturn("installation");
            when(rs.getString(2)).thenReturn("token");
            when(rs.getString(3)).thenReturn("production");
            when(rs.getString(4)).thenReturn("r");
            when(rs.getString(5)).thenReturn("evening");
            when(rs.getObject(6, LocalDateTime.class)).thenReturn(now.toLocalDateTime().minusMinutes(5));
            var row = mapper.mapRow(rs, 0);
            var result = mock(JdbcClient.MappedQuerySpec.class);
            when(result.list()).thenReturn(List.of(row, row, row, row, row));
            return result;
        });
        var region = new WeatherRegion("r", "안산 일동", true, 1, 1, null, null);
        when(regions.findById("r")).thenReturn(Optional.of(region));
        var day = new Day(now.toLocalDate().plusDays(1), 0.0, 5.0, null, null);
        when(forecasts.findStoredDays(eq(region), any(), eq(now))).thenReturn(List.of(day));
        when(apple.send(eq("token"), eq("production"), any(), any(), eq("2026-12-08-evening")))
                .thenReturn(ApplePushClient.Outcome.ACCEPTED, ApplePushClient.Outcome.RETRY,
                        ApplePushClient.Outcome.INVALID_DEVICE);
        job.sendDueNotifications();
        verify(forecasts).findStoredDays(eq(region), any(), eq(now));
        verify(apple, times(3)).send(eq("token"), eq("production"), any(), any(), eq("2026-12-08-evening"));
        verify(db).sql(contains("delete from weather_subscription"));
        verify(db).sql(contains("delete from weather_push_delivery where installation"));
        job.cleanOldDeliveries();
        verify(db).sql(contains("delete from weather_push_delivery where local_day"));
    }
}
