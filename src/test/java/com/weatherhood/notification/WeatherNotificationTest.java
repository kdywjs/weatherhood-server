package com.weatherhood.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.weatherhood.auth.dto.SessionIdentity;
import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.today.entity.WeatherRegion;
import com.weatherhood.today.repository.WeatherRegionRepository;
import com.weatherhood.weekly.dto.WeeklyWeatherResponse.Day;
import com.weatherhood.weekly.dto.WeeklyWeatherResponse.Period;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class WeatherNotificationTest {
    private final JdbcClient db = mock(JdbcClient.class);
    private final JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
    private final WeatherRegionRepository regions = mock(WeatherRegionRepository.class);
    private final WeatherRegion region = new WeatherRegion("r", "서울 선릉", true, 61, 125, null, null);
    private final PushRegistrationRequest request = new PushRegistrationRequest("01".repeat(32), "production", "r", null, "21:00");
    private final LocalDate date = LocalDate.of(2026, 12, 9);

    @BeforeEach
    void prepare() {
        when(db.sql(anyString())).thenReturn(statement);
        when(regions.findById("r")).thenReturn(Optional.of(region));
    }

    @Test
    void composesOnlySupportedFactsForTargetDay() {
        for (String type : new String[]{"rain", "shower", "snow", "rain_snow"}) {
            var day = new Day(date, null, null, null, new Period(null, null, type));
            var message = WeatherPush.forecast("r", region.name(), day, true);
            assertThat(message.title()).contains("선릉엔 내일 오후에").doesNotContain("부터");
            assertThat(message.targetDate()).isEqualTo(date);
        }
        var unknown = new Period(null, null, null);
        var dry = new Period(null, "clear", "none");
        assertThat(WeatherPush.forecast("r", region.name(), new Day(date, null, null, dry, unknown), false)).isNull();
        assertThat(WeatherPush.forecast("r", region.name(), new Day(date, -2.0, 3.0, dry, dry), false).body())
                .contains("-2도", "3도");
        assertThat(WeatherPush.forecast("r", region.name(), new Day(date, null, 0.0, dry, dry), false).body())
                .contains("최고", "0도");
        assertThat(WeatherPush.forecast("r", region.name(), new Day(date, 0.0, null, dry, dry), false).body())
                .contains("최저", "0도");
    }

    @Test
    void subscriptionRequiresSecretSupportedRegionAndAtLeastOneSlot() {
        var api = new WeatherSubscriptionController(db, regions);
        var secret = "ab".repeat(32);
        assertThatThrownBy(() -> api.deleteSubscription("wrong")).isInstanceOf(ApplicationException.class);
        assertThat(api.saveSubscription(secret, request).data()).containsEntry("saved", true);
        assertThat(api.deleteSubscription(secret).data()).containsEntry("saved", true);
        assertThatThrownBy(() -> api.saveSubscription(secret, new PushRegistrationRequest("00", "production", "r", null, null)))
                .isInstanceOf(ApplicationException.class);
        when(regions.findById("r")).thenReturn(Optional.of(new WeatherRegion("r", "동네", false, null, null, null, null)));
        assertThatThrownBy(() -> api.saveSubscription(secret, request)).isInstanceOf(ApplicationException.class);
        when(regions.findById("r")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> api.saveSubscription(secret, request)).isInstanceOf(ApplicationException.class);
    }

    @Test
    void devTestRequiresAppleAcceptanceAndLimitsRepeatedRequests() {
        var apple = mock(ApplePushClient.class);
        var api = new PushTestController(apple, db, regions, Clock.systemUTC());
        var session = new SessionIdentity(UUID.randomUUID(), "hash");
        assertThat(api.sendTestNotification(session, request).getStatusCode().value()).isEqualTo(503);
        when(apple.available()).thenReturn(true);
        when(statement.update()).thenReturn(0, 1, 1);
        assertThat(api.sendTestNotification(session, request).getStatusCode().value()).isEqualTo(429);
        verify(apple, never()).send(any(), any(), any(), any(), any());
        when(apple.send(eq(request.deviceToken()), eq("production"), any(), any(), eq("weatherhood-test")))
                .thenReturn(ApplePushClient.Outcome.ACCEPTED, ApplePushClient.Outcome.INVALID_DEVICE);
        assertThat(api.sendTestNotification(session, request).getStatusCode().value()).isEqualTo(200);
        assertThat(api.sendTestNotification(session, request).getStatusCode().value()).isEqualTo(502);
        verify(db, org.mockito.Mockito.times(3)).sql(contains("interval '1 minute'"));
    }
}
