package com.weatherhood.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.weatherhood.TestcontainersConfiguration;
import com.weatherhood.today.repository.WeatherRegionRepository;
import com.weatherhood.weekly.dto.WeeklyWeatherResponse.Day;
import com.weatherhood.weekly.service.WeeklyWeatherService;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("integration")
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class PushScheduleIntegrationTest {
    @Autowired
    JdbcClient db;
    @Autowired
    WeatherSubscriptionController subscriptions;
    @Autowired
    WeatherRegionRepository regions;
    @Autowired
    TransactionTemplate transactions;

    @Test
    void retriesTransientFailureOnceAndKeepsAcceptedSlotAcrossReruns() {
        var time = OffsetDateTime.parse("2026-12-08T21:01:00+09:00");
        String region = db.sql("select id from weather_region where supported and nx is not null limit 1")
                .query(String.class).single();
        var apple = mock(ApplePushClient.class);
        var forecasts = mock(WeeklyWeatherService.class);
        var job = new WeatherNotificationJob(db, Clock.fixed(time.toInstant(), time.getOffset()), forecasts, regions,
                apple, transactions);
        var setup = new PushRegistration("cd".repeat(32), "production", region, null, "21:00");
        String secret = "ef".repeat(32);
        subscriptions.saveSubscription(secret, setup);
        db.sql("update weather_subscription set changed_at = ? where device_token = ?")
                .params(time.minusMinutes(5), setup.deviceToken()).update();
        subscriptions.saveSubscription(secret, setup);
        var day = new Day(time.toLocalDate().plusDays(1), -2.0, 5.0, null, null);
        when(forecasts.findStoredDays(any(), any(), any())).thenReturn(List.of(day));
        when(apple.available()).thenReturn(true);
        when(apple.send(eq(setup.deviceToken()), eq("production"), any(), any(), eq("2026-12-08-evening")))
                .thenReturn(ApplePushClient.Outcome.RETRY, ApplePushClient.Outcome.ACCEPTED);
        job.sendDueNotifications();
        job.sendDueNotifications();
        job.sendDueNotifications();
        verify(apple, times(2)).send(eq(setup.deviceToken()), eq("production"), any(), any(), eq("2026-12-08-evening"));
        assertThat(db.sql("select count(*) from weather_push_delivery").query(Integer.class).single()).isOne();
        subscriptions.deleteSubscription(secret);
        assertThat(db.sql("select count(*) from weather_push_delivery").query(Integer.class).single()).isZero();
    }
}
