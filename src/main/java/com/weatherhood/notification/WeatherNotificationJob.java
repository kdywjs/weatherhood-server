package com.weatherhood.notification;

import static com.weatherhood.today.service.WeatherSchedule.KST;

import com.weatherhood.today.repository.WeatherRegionRepository;
import com.weatherhood.weekly.service.WeeklyWeatherService;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** 한국 시각 예약을 조회하고 기기 설정을 잠근 뒤 유효 시간 안의 알림을 한 회차씩 발송한다. */
@Component
class WeatherNotificationJob {
    private final JdbcClient db;
    private final Clock clock;
    private final WeeklyWeatherService forecasts;
    private final WeatherRegionRepository regions;
    private final ApplePushClient apple;
    private final TransactionTemplate transactions;

    WeatherNotificationJob(JdbcClient db, Clock clock, WeeklyWeatherService forecasts, WeatherRegionRepository regions,
                           ApplePushClient apple, TransactionTemplate transactions) {
        this.db = db;
        this.clock = clock;
        this.forecasts = forecasts;
        this.regions = regions;
        this.apple = apple;
        this.transactions = transactions;
    }

    private record Due(String installation, String token, String environment, String region, String slot,
                       LocalDateTime scheduled) {
    }

    private record ForecastKey(String region, LocalDate date, boolean evening) {
    }

    @Scheduled(fixedDelay = 15000, scheduler = "pushScheduler")
    void sendDueNotifications() {
        if (!apple.available()) {
            return;
        }
        var now = OffsetDateTime.ofInstant(clock.instant(), KST);
        var messages = new HashMap<ForecastKey, Optional<WeatherPush>>();
        var due = db.sql("""
                select s.installation,s.device_token,s.environment,s.region_id,t.slot,t.scheduled
                from weather_subscription s
                cross join (select cast(? as date) as day union select cast(? as date)) d
                cross join lateral
                  (values ('morning', d.day + s.morning), ('evening', d.day + s.evening))
                  t(slot,scheduled)
                where t.scheduled <= ? and t.scheduled > ? and
                      t.scheduled at time zone 'Asia/Seoul' >= s.changed_at
                  and not exists (select 1 from weather_push_delivery d where d.installation = s.installation
                      and d.local_day = cast(t.scheduled as date) and d.slot = t.slot)
                order by t.scheduled, s.installation
                """).params(now.toLocalDate(), now.minusMinutes(30).toLocalDate(), now.toLocalDateTime(),
                        now.minusMinutes(30).toLocalDateTime()).query((rs, row) ->
                new Due(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getObject(6, LocalDateTime.class))).list();
        for (var item : due) {
            boolean evening = item.slot().equals("evening");
            var targetDate = item.scheduled().toLocalDate().plusDays(evening ? 1 : 0);
            var key = new ForecastKey(item.region(), targetDate, targetDate.isAfter(now.toLocalDate()));
            var message = messages.computeIfAbsent(key, ignored -> composeMessage(key, now));
            message.ifPresent(push -> transactions.executeWithoutResult(status -> sendCurrent(item, push)));
        }
    }

    private Optional<WeatherPush> composeMessage(ForecastKey key, OffsetDateTime now) {
        return regions.findById(key.region()).flatMap(region ->
                forecasts.findStoredDays(region, now.toLocalDate().atStartOfDay(KST).toOffsetDateTime(), now)
                        .stream().filter(day -> day.date().equals(key.date())).findFirst()
                        .map(day -> WeatherPush.forecast(region.id(), region.name(), day, key.evening())));
    }

    private void sendCurrent(Due item, WeatherPush message) {
        var scheduled = item.scheduled().atZone(KST);
        var expires = scheduled.plusMinutes(30).toInstant();
        if (!clock.instant().isBefore(expires)) {
            return;
        }
        boolean current = db.sql("""
                select installation from weather_subscription where installation = ? and device_token = ?
                  and changed_at <= ? for update skip locked
                """).params(item.installation(), item.token(), scheduled.toOffsetDateTime()).query(String.class)
                .optional().isPresent();
        if (!current) {
            return;
        }
        var date = scheduled.toLocalDate();
        int claimed = db.sql("insert into weather_push_delivery values (?, ?, ?) on conflict do nothing")
                .params(item.installation(), date, item.slot()).update();
        if (claimed == 0) {
            return;
        }
        var result = apple.send(item.token(), item.environment(), message, expires, date + "-" + item.slot());
        if (result == ApplePushClient.Outcome.RETRY) {
            db.sql("delete from weather_push_delivery where installation = ? and local_day = ? and slot = ?")
                    .params(item.installation(), date, item.slot()).update();
        } else if (result == ApplePushClient.Outcome.INVALID_DEVICE) {
            db.sql("delete from weather_subscription where installation = ?").param(item.installation()).update();
        }
    }

    @Scheduled(cron = "0 0 3 * * *", zone = "Asia/Seoul", scheduler = "pushScheduler")
    void cleanOldDeliveries() {
        db.sql("delete from weather_push_delivery where local_day < ?")
                .param(LocalDate.now(clock.withZone(KST)).minusDays(7)).update();
    }
}
