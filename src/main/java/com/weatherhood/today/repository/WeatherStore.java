package com.weatherhood.today.repository;

import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.dto.ExactPrecipitation;
import com.weatherhood.today.dto.PollutantReading;
import com.weatherhood.today.dto.PrecipitationRange;
import com.weatherhood.today.dto.SunEvent;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.entity.WeatherRegion;
import com.weatherhood.today.entity.WeatherValue;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * 정규화 자료·수집 시도·일일 호출량의 PostgreSQL 저장소.
 *
 * <p>날씨값은 출처·위치·항목·대상 시각의 유일 키로 갱신한다.
 * 트랜잭션은 DB 연산에만 적용하며 외부 HTTP 호출을 포함하지 않는다.
 */
@Repository
public class WeatherStore {
    private final EntityManager entityManager;
    private final JsonMapper jsonMapper;

    /**
     * 의존 객체와 외부 설정을 받아 WeatherStore를 구성한다.
     *
     * @param entityManager JPA 및 네이티브 SQL 실행기
     * @param jsonMapper    날씨 자료 JSON 변환기
     */
    public WeatherStore(EntityManager entityManager, JsonMapper jsonMapper) {
        this.entityManager = entityManager;
        this.jsonMapper = jsonMapper;
    }

    /**
     * 항목별 최신 유효값을 원자적으로 저장한다.
     *
     * <p>null은 기존 값을 덮지 않는다. 같은 발표 시각이면 더 최근 수집값만 반영한다.
     *
     * @param values    저장할 정규화 자료
     * @param collected 수집 시각
     */
    @Transactional
    public void saveWeatherData(List<WeatherDatum> values, OffsetDateTime collected) {
        for (WeatherDatum datum : values) {
            if (datum.value() == null) {
                continue;
            }
            entityManager.createNativeQuery("""
                            insert into weather_value(source,location,field,target,issued,collected,payload)
                            values (:source,:location,:field,:target,:issued,:collected,:payload)
                            on conflict(source,location,field,target) do update
                            set issued=excluded.issued,collected=excluded.collected,payload=excluded.payload
                            where excluded.issued > weather_value.issued or
                            (excluded.issued = weather_value.issued and excluded.collected >= weather_value.collected)
                            """).setParameter("source", datum.source().name()).setParameter("location", datum.location())
                    .setParameter("field", datum.field().name()).setParameter("target", datum.target())
                    .setParameter("issued", datum.issued())
                    .setParameter("collected", collected)
                    .setParameter("payload", jsonMapper.writeValueAsString(datum.value())).executeUpdate();
        }
    }

    /**
     * 공급 위치별 저장 자료를 조회한다. 이 단계에서는 오래된 자료를 걸러내지 않는다.
     *
     * @param locations 공유 공급 위치 집합
     * @param start     대상 시각 하한(포함)
     * @param end       대상 시각 상한(제외)
     * @return 저장 자료; 유효성은 조합 단계에서 판단
     */
    @Transactional(readOnly = true)
    public List<WeatherDatum> findWeatherData(Set<String> locations, OffsetDateTime start, OffsetDateTime end) {
        if (locations.isEmpty()) {
            return List.of();
        }
        return entityManager.createQuery(
                        """
                        from WeatherValue where location in :locations and target >= :start and target < :end
                        and source not in ('MID_LAND', 'MID_TEMP')
                        """,
                        WeatherValue.class)
                .setParameter("locations", locations).setParameter("start", start).setParameter("end", end)
                .getResultList().stream().map(this::toWeatherDatum).toList();
    }

    /**
     * 날짜 조회 범위보다 앞선 기온과 먼지 관측을 지역별 인덱스에서 각각 한 건까지 읽는다.
     * 시간 슬롯에 복사하지 않고 현재 요약의 마지막 정상값으로만 사용한다.
     *
     * @param region 조회할 격자와 항목별 측정소
     * @param before 기존 조회 범위의 시작(제외)
     * @param now 조회 시각 이후 발표 제외
     * @return 보관 중인 관측 중 각 항목의 마지막 값
     */
    @Transactional(readOnly = true)
    public List<WeatherDatum> findPreviousObservations(WeatherRegion region, OffsetDateTime before, OffsetDateTime now) {
        List<?> rows = entityManager.createNativeQuery("""
                        select observation.* from (values
                            ('OBSERVATION', cast(:grid as text), 'TEMPERATURE'),
                            ('AIR', cast(:pm10 as text), 'PM10'), ('AIR', cast(:pm25 as text), 'PM25')
                        ) as requested(source, location, field)
                        cross join lateral (
                            select v.* from weather_value v where v.source = requested.source
                            and v.location = requested.location and v.field = requested.field
                            and v.target < :before and v.issued <= :now order by v.target desc limit 1
                        ) observation
                        """, WeatherValue.class)
                .setParameter("grid", region.grid()).setParameter("pm10", region.pm10Station())
                .setParameter("pm25", region.pm25Station()).setParameter("before", before).setParameter("now", now)
                .getResultList();
        return rows.stream().map(WeatherValue.class::cast).map(this::toWeatherDatum).toList();
    }

    /**
     * 주간 목록의 격자·기간·항목에 해당하는 저장 예보를 조회한다.
     *
     * @param grid 기상 격자
     * @param start 한국 날짜 하한(포함)
     * @param end 한국 날짜 상한(제외)
     * @return 최신 발표로 갱신된 단기예보
     */
    @Transactional(readOnly = true)
    public List<WeatherDatum> findWeeklyForecast(String grid, OffsetDateTime start, OffsetDateTime end) {
        return entityManager.createQuery("""
                        from WeatherValue where location = :grid and source = 'SHORT'
                        and field in ('MIN', 'MAX', 'SKY', 'PRECIPITATION_TYPE')
                        and target >= :start and target < :end
                        """, WeatherValue.class)
                .setParameter("grid", grid).setParameter("start", start).setParameter("end", end)
                .getResultList().stream().map(this::toWeatherDatum).toList();
    }

    /**
     * 주간 전용 일 기온·반일 자료의 검증된 저장본을 조회한다.
     *
     * @param landCode 중기 육상 권역, 미매핑이면 null
     * @param temperatureCode 중기 기온 지점, 미매핑이면 null
     * @param start 한국 날짜 하한(포함)
     * @param end 한국 날짜 상한(제외)
     * @param now 미래 발표를 제외할 조회 시각
     * @return 해당 코드와 날짜의 유효한 중기 자료
     */
    @Transactional(readOnly = true)
    public List<WeatherDatum> findMidRangeForecast(String landCode, String temperatureCode, OffsetDateTime start,
                                                OffsetDateTime end, OffsetDateTime now) {
        if (landCode == null && temperatureCode == null) {
            return List.of();
        }
        return entityManager.createQuery("""
                        from WeatherValue
                        where ((source = 'MID_LAND' and location = :landCode)
                            or (source = 'MID_TEMP' and location = :temperatureCode))
                        and target >= :start and target < :end and issued <= :now
                        """, WeatherValue.class)
                .setParameter("landCode", landCode).setParameter("temperatureCode", temperatureCode)
                .setParameter("start", start).setParameter("end", end)
                .setParameter("now", now)
                .getResultList().stream().map(this::toWeatherDatum).toList();
    }

    /** 완전히 수집된 최신 단기 발표의 시간별 예보가 선택 날짜 전에 끝나는지 확인한다.
     * @param grid 격자
     * @param release 단기 발표 시각
     * @param start 선택 날짜 시작
     * @return 공급 범위 종료가 확인되면 true
     */
    @Transactional(readOnly = true)
    public boolean endsBeforeDate(String grid, OffsetDateTime release, OffsetDateTime start) {
        String key = new Request(WeatherSource.SHORT, grid, release).key();
        return (Boolean) entityManager.createNativeQuery("""
                select exists(select 1 from weather_collection where id=:key and last_success is not null)
                  and coalesce((select max(target) < :start from weather_value
                         where source='SHORT' and location=:grid and issued=:release
                           and field not in ('MIN','MAX')), false)
                """).setParameter("key", key).setParameter("grid", grid).setParameter("release", release)
                .setParameter("start", start).getSingleResult();
    }

    private WeatherDatum toWeatherDatum(WeatherValue value) {
        WeatherField field = WeatherField.valueOf(value.field());
        Class<?> type = switch (field) {
            case LIGHTNING -> Boolean.class;
            case SKY, PRECIPITATION_TYPE -> String.class;
            case PM10, PM25 -> PollutantReading.class;
            case SUNRISE, SUNSET -> SunEvent.class;
            case PRECIPITATION_AMOUNT ->
                    jsonMapper.readTree(value.payload()).path("kind").asString().equals("exact")
                            ? ExactPrecipitation.class : PrecipitationRange.class;
            default -> Double.class;
        };
        return new WeatherDatum(WeatherSource.valueOf(value.source()), value.location(), field,
                value.target().withOffsetSameInstant(ZoneOffset.ofHours(9)),
                value.issued().withOffsetSameInstant(ZoneOffset.ofHours(9)),
                jsonMapper.readValue(value.payload(), type));
    }

    /**
     * 수집 요청의 다음 시도 가능 시각을 조회한다.
     *
     * @param key 공급 유형·위치·발표 시각을 포함한 수집 키
     * @return 다음 시도 가능 시각, 저장 이력이 없으면 null
     */
    @Transactional(readOnly = true)
    public OffsetDateTime findNextAttemptTime(String key) {
        var rows = entityManager.createNativeQuery("select next_attempt from weather_collection where id=:id",
                OffsetDateTime.class).setParameter("id", key).getResultList();
        return rows.isEmpty() ? null : (OffsetDateTime) rows.getFirst();
    }

    /**
     * 공급처의 한국 날짜별 호출 사용량을 원자적으로 증가시킨다.
     *
     * @param provider 공급처 식별자
     * @param date     호출량 집계 날짜
     * @param limit    양수 일일 호출 상한
     * @return 한도 내에서 예약했으면 true, 이미 한도에 도달했으면 false
     */
    @Transactional
    public boolean tryReserveProviderCall(String provider, LocalDate date, int limit) {
        return !entityManager.createNativeQuery("""
                        insert into weather_request_quota(provider,request_date,calls) values(:provider,:date,1)
                        on conflict(provider,request_date) do update set calls=weather_request_quota.calls+1
                        where weather_request_quota.calls < :limit returning calls
                        """, Integer.class).setParameter("provider", provider).setParameter("date", date)
                .setParameter("limit", limit).getResultList().isEmpty();
    }

    /** Locks the daily KMA counter before taking any batch worker lock.
     * @param date Korean call date
     */
    @Transactional
    public void lockKmaQuota(LocalDate date) {
        entityManager.createNativeQuery("""
                insert into weather_request_quota(provider,request_date,calls) values('kma',:date,0)
                on conflict(provider,request_date) do nothing
                """).setParameter("date", date).executeUpdate();
        entityManager.createNativeQuery("""
                select calls from weather_request_quota where provider='kma' and request_date=:date for update
                """).setParameter("date", date).getSingleResult();
    }

    /** Reserves a batch call while protecting the shared short-forecast allocation.
     * @param date Korean call date
     * @param totalLimit total daily KMA calls
     * @param batchLimit aggregate batch call limit
     * @param shortLimit combined today and weekly short-forecast call limit
     * @param shortForecast whether the call belongs to the short-forecast allocation
     * @return true when the call was reserved
     */
    @Transactional
    public boolean tryReserveKmaBatchCall(LocalDate date, int totalLimit, int batchLimit, int shortLimit,
                                          boolean shortForecast) {
        batchLimit = Math.min(batchLimit, Math.max(0, totalLimit - 500));
        shortLimit = Math.min(shortLimit, 270);
        lockKmaQuota(date);
        entityManager.createNativeQuery("""
                insert into kma_batch_quota(request_date) values(:date) on conflict do nothing
                """).setParameter("date", date).executeUpdate();
        Object[] counts = (Object[]) entityManager.createNativeQuery("""
                select batch_calls,short_calls from kma_batch_quota where request_date=:date for update
                """).setParameter("date", date).getSingleResult();
        int batchCalls = ((Number) counts[0]).intValue();
        int shortCalls = ((Number) counts[1]).intValue();
        int protectedCalls = shortForecast ? 0 : Math.max(0, shortLimit - shortCalls);
        if (batchCalls + 1 + protectedCalls > batchLimit || (shortForecast && shortCalls >= shortLimit)
                || !tryReserveProviderCall("kma", date, totalLimit - protectedCalls)) {
            return false;
        }
        entityManager.createNativeQuery("""
                update kma_batch_quota set batch_calls=batch_calls+1,short_calls=short_calls+:short
                where request_date=:date
                """).setParameter("short", shortForecast ? 1 : 0).setParameter("date", date).executeUpdate();
        return true;
    }

    /**
     * 수집 시각·다음 시도 시각과 성공 여부를 저장한다.
     *
     * @param key     공급 유형·위치·발표 시각을 포함한 수집 키
     * @param now     현재 시각
     * @param next    다음 수집 시도가 가능한 시각
     * @param success 이번 수집 성공 여부
     */
    @Transactional
    public void recordCollectionAttempt(String key, OffsetDateTime now, OffsetDateTime next, boolean success) {
        entityManager.createNativeQuery("""
                        insert into weather_collection(id,next_attempt,last_attempt,last_success)
                        values(:id,:next,:now,:success)
                        on conflict(id) do update set next_attempt=excluded.next_attempt,
                        last_attempt=excluded.last_attempt,
                        last_success=coalesce(excluded.last_success,weather_collection.last_success)
                        """).setParameter("id", key).setParameter("next", next).setParameter("now", now)
                .setParameter("success", success ? now : null).executeUpdate();
    }

    /**
     * 공급처 호출 직전의 실제 시각과 대상 발표를 기록한다.
     * @param request 수집 대상
     * @param retryOfAttemptId 자동 재시도를 예약한 최초 타임아웃 시도의 ID, 일반 시도는 null
     * @param startedAt 실제 시도 시작 시각
     * @return 이번 시도의 식별자
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 1)
    public long startCollectionAttempt(Request request, Long retryOfAttemptId, OffsetDateTime startedAt) {
        return (Long) entityManager.createNativeQuery("""
                        insert into weather_collection_attempt
                        (provider, source, location, issued, retry_of_attempt_id, started_at)
                        values(:provider, :source, :location, :issued, :retryOfAttemptId, :startedAt) returning id
                        """, Long.class)
                .setParameter("provider", request.provider()).setParameter("source", request.source().name())
                .setParameter("location", request.location()).setParameter("issued", request.release())
                .setParameter("retryOfAttemptId", retryOfAttemptId).setParameter("startedAt", startedAt)
                .getSingleResult();
    }

    /**
     * 수집 시도의 완료 결과를 기록한다.
     * @param id 시도 식별자
     * @param outcome 성공·부분·실패
     * @param reason 실패 사유 코드
     * @param finishedAt 공급 클라이언트의 결과를 받은 시각
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 1)
    public void finishCollectionAttempt(long id, String outcome, String reason, OffsetDateTime finishedAt) {
        entityManager.createNativeQuery("""
                        update weather_collection_attempt set finished_at=:finishedAt,
                        outcome=:outcome, failure_reason=:reason, outcome_policy=11 where id=:id
                        """).setParameter("outcome", outcome).setParameter("reason", reason)
                .setParameter("id", id).setParameter("finishedAt", finishedAt).executeUpdate();
    }
}
