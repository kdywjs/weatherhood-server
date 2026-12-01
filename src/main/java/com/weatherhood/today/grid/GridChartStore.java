package com.weatherhood.today.grid;

import static com.weatherhood.today.service.WeatherSchedule.KST;

import com.weatherhood.today.repository.WeatherStore;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 전국 단기 격자 작업 선점·호출 예약·항목별 최신값을 PostgreSQL 트랜잭션으로 관리한다. */
@Repository
class GridChartStore {
    private final JdbcClient jdbc;
    private final WeatherStore weather;
    private final JsonMapper mapper;
    private final int kmaDailyLimit;

    GridChartStore(JdbcClient jdbc, WeatherStore weather, JsonMapper mapper,
                   @Value("${weather.kma-daily-limit:1000}") int kmaDailyLimit) {
        this.jdbc = jdbc;
        this.weather = weather;
        this.mapper = mapper;
        this.kmaDailyLimit = kmaDailyLimit;
    }

    record Claim(GridChart chart, UUID owner, OffsetDateTime reservedAt) {
    }

    private record ChartAttempt(GridChart chart, int attempts, String outcome, OffsetDateTime nextAttempt) {
    }

    /** 오늘 작업자와 면 이력을 공유해 주간 면을 한 장 선점한다. */
    @Transactional
    public Optional<Claim> claimNextWeeklyChart(OffsetDateTime now, int totalLimit, int batchLimit, int shortLimit) {
        weather.lockKmaQuota(now.toLocalDate());
        var slot = jdbc.sql("""
                select owner is not null, case when call_date=:date then calls else 0 end
                from short_grid_worker where id=1 and available_at <= :now for update skip locked
                """).param("date", now.toLocalDate()).param("now", now)
                .query((rs, row) -> new Object[]{rs.getBoolean(1), rs.getInt(2)}).optional();
        if (slot.isEmpty()) {
            return Optional.empty();
        }
        if ((Boolean) slot.get()[0]) {
            jdbc.sql("update short_grid_chart set outcome='LEASE_EXPIRED' where outcome='RUNNING'").update();
            jdbc.sql("update short_grid_worker set owner=null where id=1").update();
        }
        int todayCalls = (Integer) slot.get()[1];
        int shortCalls = jdbc.sql("select short_calls from kma_batch_quota where request_date=:date")
                .param("date", now.toLocalDate()).query(Integer.class).optional().orElse(0);
        // 주간 최초 수집 87면을 상한으로 두어 오늘 135면과 최대 48회 복구 여유를 남긴다.
        if (shortCalls - todayCalls >= 87) {
            return Optional.empty();
        }
        int pendingToday = countPendingTodayCharts(now);
        // 주간 수집 전에 오늘의 미시도 면과 최대 48회의 복구 여유를 같은 단기 한도 안에 남긴다.
        if (shortCalls + 1 + pendingToday + 48 > shortLimit) {
            return Optional.empty();
        }
        var attempts = jdbc.sql("""
                select issued,target,field,attempts,outcome,next_attempt from short_grid_chart
                where issued >= :earliest and target >= :start and target < :end
                """).param("start", now.toLocalDate().atStartOfDay(KST).toOffsetDateTime())
                .param("earliest", now.toLocalDate().atStartOfDay(KST).minusHours(1).toOffsetDateTime())
                .param("end", now.toLocalDate().plusDays(6).atStartOfDay(KST).toOffsetDateTime())
                .query((rs, row) -> new ChartAttempt(new GridChart(
                        rs.getObject(1, OffsetDateTime.class).atZoneSameInstant(KST).toOffsetDateTime(),
                        rs.getObject(2, OffsetDateTime.class).atZoneSameInstant(KST).toOffsetDateTime(),
                        GridChart.Element.valueOf(rs.getString(3))), rs.getInt(4), rs.getString(5),
                        rs.getObject(6, OffsetDateTime.class))).list().stream()
                .collect(Collectors.toMap(ChartAttempt::chart, value -> value));
        var chart = WeeklyGridPlan.chartsAt(now).stream().filter(candidate -> {
            var attempt = attempts.get(candidate);
            return attempt == null || (!attempt.outcome().equals("COMPLETE") && attempt.attempts() < 2
                    && !attempt.nextAttempt().isAfter(now));
        }).min(Comparator.comparingInt((GridChart candidate) -> attempts.containsKey(candidate) ? 1 : 0)
                .thenComparing(GridChart::target).thenComparing(candidate -> candidate.element().name()));
        if (chart.isEmpty() || findMappedCells().isEmpty()
                || !weather.tryReserveKmaBatchCall(now.toLocalDate(), totalLimit, batchLimit, shortLimit, true)) {
            return Optional.empty();
        }
        UUID owner = UUID.randomUUID();
        jdbc.sql("update short_grid_worker set owner=:owner, available_at=:lease where id=1")
                .param("owner", owner).param("lease", now.plusMinutes(2)).update();
        bindChart("""
                insert into short_grid_chart(issued,target,field,attempts,next_attempt,outcome)
                values (:issued,:target,:field,1,:retry,'RUNNING')
                on conflict (issued,target,field) do update set attempts=short_grid_chart.attempts+1,
                    next_attempt=excluded.next_attempt, outcome='RUNNING'
                """, chart.get()).param("retry", now.plusMinutes(5)).update();
        return Optional.of(new Claim(chart.get(), owner, now));
    }

    private int countPendingTodayCharts(OffsetDateTime now) {
        var today = now.toLocalDate().atStartOfDay(KST).toOffsetDateTime();
        return jdbc.sql("""
                select count(*) from (
                    select day_start + make_interval(hours => h) as issued,
                           day_start + make_interval(hours => t) as target, field
                    from (values (cast(:today as timestamptz)), (cast(:tomorrow as timestamptz))) days(day_start)
                    cross join (values (-1), (8), (17)) releases(h)
                    cross join generate_series(0,23) t
                    cross join (values ('TMP'), ('SKY'), ('PTY')) vars(field)
                    where t > h
                ) plan left join short_grid_chart c using (issued,target,field)
                where issued < :tomorrow and c.attempts is null
                  and least(target, cast(:now as timestamptz)) <= issued + interval '12 hours'
                """).param("today", today).param("tomorrow", today.plusDays(1)).param("now", now)
                .query(Integer.class).single();
    }

    /** 현재 한국 날짜와 가용한 다음 날 1차 작업 중 미완료 차트 한 장만 선점한다. */
    @Transactional
    public Optional<Claim> claimNextChart(OffsetDateTime now, int batchLimit, int sharedCeiling) {
        weather.lockKmaQuota(now.toLocalDate());
        var slot = jdbc.sql("""
                select owner is not null from short_grid_worker
                where id=1 and available_at <= :now and (call_date is distinct from :date or calls < :cap)
                for update skip locked
                """).param("now", now).param("date", now.toLocalDate()).param("cap", batchLimit)
                .query(Boolean.class).optional();
        if (slot.isEmpty()) {
            return Optional.empty();
        }
        if (slot.get()) {
            jdbc.sql("update short_grid_chart set outcome='LEASE_EXPIRED' where outcome='RUNNING'").update();
            jdbc.sql("update short_grid_worker set owner=null where id=1").update();
        }
        var chart = jdbc.sql("""
                select issued, target, field from (
                    select day_start + make_interval(hours => h) as issued,
                           day_start + make_interval(hours => t) as target, field
                    from (values (cast(:today as timestamptz)), (cast(:tomorrow as timestamptz))) days(day_start)
                    cross join (values (-1), (8), (17)) releases(h)
                    cross join generate_series(0,23) t
                    cross join (values ('TMP'), ('SKY'), ('PTY')) vars(field)
                    where t > h
                ) plan left join short_grid_chart c using (issued,target,field)
                where exists (select 1 from weather_region where supported and nx is not null and ny is not null)
                  and issued <= :available and least(target, cast(:now as timestamptz)) <= issued + interval '12 hours'
                  and (c.attempts is null or
                    (c.outcome <> 'COMPLETE' and c.attempts < 2 and c.next_attempt <= :now))
                order by issued desc, coalesce(c.attempts,0), target, field limit 1
                """).param("today", now.toLocalDate().atStartOfDay(KST).toOffsetDateTime())
                .param("tomorrow", now.toLocalDate().plusDays(1).atStartOfDay(KST).toOffsetDateTime())
                .param("available", now.minusMinutes(12)).param("now", now)
                .query((rs, row) -> new GridChart(rs.getObject(1, OffsetDateTime.class).atZoneSameInstant(KST)
                        .toOffsetDateTime(), rs.getObject(2, OffsetDateTime.class).atZoneSameInstant(KST)
                        .toOffsetDateTime(), GridChart.Element.valueOf(rs.getString(3)))).optional();
        if (chart.isEmpty() || !weather.tryReserveKmaBatchCall(now.toLocalDate(), kmaDailyLimit, sharedCeiling,
                270, true)) {
            return Optional.empty();
        }
        UUID owner = UUID.randomUUID();
        var leaseEnd = now.plusMinutes(2);
        jdbc.sql("""
                update short_grid_worker set owner=:owner, available_at=:lease, call_date=:date,
                    calls=case when call_date=:date then calls+1 else 1 end where id=1
                """).param("owner", owner).param("lease", leaseEnd).param("date", now.toLocalDate()).update();
        bindChart("""
                insert into short_grid_chart(issued,target,field,attempts,next_attempt,outcome)
                values (:issued,:target,:field,1,:retry,'RUNNING')
                on conflict (issued,target,field) do update set attempts=short_grid_chart.attempts+1,
                    next_attempt=excluded.next_attempt, outcome='RUNNING'
                """, chart.get()).param("retry", now.plusMinutes(5)).update();
        return Optional.of(new Claim(chart.get(), owner, now));
    }

    /** 자료와 완료 상태를 함께 커밋한다. 만료 뒤 다른 작업자가 선점했으면 응답을 폐기한다. */
    @Transactional
    public void finishChart(Claim claim, Map<String, Object> payloads, OffsetDateTime now, String failure,
                            OffsetDateTime nextCall) {
        if (jdbc.sql("select id from short_grid_worker where id=1 and owner=:owner and available_at > :now for update")
                .param("owner", claim.owner()).param("now", now).query(Integer.class).optional().isEmpty()) {
            return;
        }
        var chart = claim.chart();
        if (!payloads.isEmpty()) {
            bindChart("""
                    insert into weather_value(source,location,field,target,issued,collected,payload)
                    select 'SHORT', cell.key, :field, :target, :issued, :now, cell.value::text
                    from jsonb_each(cast(:cells as jsonb)) cell order by cell.key
                    on conflict(source,location,field,target) do update set issued=excluded.issued,
                        collected=excluded.collected,payload=excluded.payload
                    where (excluded.issued,excluded.collected) >= (weather_value.issued,weather_value.collected)
                    """, chart, chart.element().field.name()).param("now", now)
                    .param("cells", mapper.writeValueAsString(payloads)).update();
        }
        bindChart("""
                update short_grid_chart set mapped=counts.total,covered=counts.valid,
                    outcome=case when :reason <> '' then :reason
                                 when counts.total > 0 and counts.valid=counts.total then 'COMPLETE'
                                 else 'PARTIAL' end, next_attempt=:retry
                from (select count(*) as total,count(v.id) as valid from
                    (select distinct nx,ny from weather_region where supported and nx is not null and ny is not null) g
                    left join weather_value v on v.location=concat(g.nx,',',g.ny) and v.field=:storedField
                        and v.source='SHORT' and v.target=:target and v.issued >= :issued and v.issued < v.target
                ) counts where issued=:issued and target=:target and field=:field
                """, chart).param("storedField", chart.element().field.name()).param("reason", failure)
                .param("retry", now.plusMinutes(5)).update();
        jdbc.sql("""
                update short_grid_worker set owner=null, available_at=case when :reason='AUTHENTICATION'
                    then 'infinity'::timestamptz else :next end where id=1
                """).param("reason", failure)
                .param("next", nextCall).update();
    }

    /** 지역 원본에서 현재 지원하는 고유 격자만 읽는다. */
    public List<Cell> findMappedCells() {
        return jdbc.sql("""
                select distinct nx,ny from weather_region where supported and nx is not null and ny is not null
                order by nx,ny
                """).query(Cell.class).list();
    }

    record Cell(int nx, int ny) {
        String location() {
            return nx + "," + ny;
        }
    }

    private JdbcClient.StatementSpec bindChart(String sql, GridChart chart) {
        return bindChart(sql, chart, chart.element().name());
    }

    private JdbcClient.StatementSpec bindChart(String sql, GridChart chart, String field) {
        return jdbc.sql(sql).param("issued", chart.issued()).param("target", chart.target()).param("field", field);
    }
}
