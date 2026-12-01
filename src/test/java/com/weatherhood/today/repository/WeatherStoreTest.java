package com.weatherhood.today.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.dto.ExactPrecipitation;
import com.weatherhood.today.dto.PollutantReading;
import com.weatherhood.today.dto.PrecipitationRange;
import com.weatherhood.today.dto.SunEvent;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.entity.WeatherValue;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import jakarta.persistence.TypedQuery;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

/** JPA 대역으로 날씨 저장·조회에 전달하는 조건과 저장값 역직렬화를 검증한다. */
class WeatherStoreTest {
    private static final String GRID = "60,127";
    private static final OffsetDateTime START = OffsetDateTime.parse("2026-11-29T00:00:00+09:00");
    private static final OffsetDateTime END = START.plusDays(1);
    private static final OffsetDateTime ISSUE = START.minusHours(1);
    private final EntityManager entityManager = mock(EntityManager.class);
    private final JsonMapper mapper = new JsonMapper();
    private final WeatherStore store = new WeatherStore(entityManager, mapper);

    @Test
    void batchReservationsProtectSharedShortCapacity() {
        Query statement = mock(Query.class, RETURNS_SELF);
        Query counts = mock(Query.class, RETURNS_SELF);
        Query quota = mock(Query.class, RETURNS_SELF);
        when(entityManager.createNativeQuery(anyString())).thenAnswer(invocation ->
                invocation.<String>getArgument(0).contains("select batch_calls,short_calls") ? counts : statement);
        when(entityManager.createNativeQuery(anyString(), eq(Integer.class))).thenReturn(quota);
        when(counts.getSingleResult()).thenReturn(new Object[] {229, 0}, new Object[] {230, 0},
                new Object[] {270, 270});
        when(quota.getResultList()).thenReturn(List.of(1));

        assertThat(store.tryReserveKmaBatchCall(START.toLocalDate(), 1000, 500, 270, false)).isTrue();
        assertThat(store.tryReserveKmaBatchCall(START.toLocalDate(), 1000, 500, 270, false)).isFalse();
        assertThat(store.tryReserveKmaBatchCall(START.toLocalDate(), 1000, 500, 270, true)).isFalse();
        verify(statement, times(3)).getSingleResult();
    }

    @Test
    void savesOnlyPresentValuesWithNaturalKeyAndCollectionTime() {
        Query query = mock(Query.class, RETURNS_SELF);
        when(entityManager.createNativeQuery(anyString())).thenReturn(query);
        var present = new WeatherDatum(WeatherSource.SHORT, GRID, WeatherField.TEMPERATURE, START, ISSUE, 12.5);
        var missing = new WeatherDatum(WeatherSource.SHORT, GRID, WeatherField.SKY, START, ISSUE, null);

        store.saveWeatherData(List.of(present, missing), START.plusMinutes(1));

        verify(entityManager).createNativeQuery(anyString());
        verify(query).setParameter("source", "SHORT");
        verify(query).setParameter("location", GRID);
        verify(query).setParameter("field", "TEMPERATURE");
        verify(query).setParameter("target", START);
        verify(query).setParameter("issued", ISSUE);
        verify(query).setParameter("collected", START.plusMinutes(1));
        verify(query).setParameter("payload", "12.5");
        verify(query).executeUpdate();
    }

    @Test
    void skipsQueriesWhenNoProviderLocationsAreMapped() {
        assertThat(store.findWeatherData(Set.of(), START, END)).isEmpty();
        assertThat(store.findMidRangeForecast(null, null, START, END, START)).isEmpty();
        verifyNoInteractions(entityManager);
    }

    @Test
    void reconstructsTypedPayloadsAndConvertsDatabaseTimesToKoreaTime() {
        var previousHour = ISSUE.withOffsetSameInstant(ZoneOffset.UTC);
        var currentHour = START.withOffsetSameInstant(ZoneOffset.UTC);
        var exact = new ExactPrecipitation(0, previousHour, currentHour);
        var range = new PrecipitationRange(1, 3.0, true, false, previousHour, currentHour);
        var pollutant = new PollutantReading(14.0, "good", previousHour, currentHour);
        var sun = new SunEvent(currentHour.plusHours(7), "서울", 37.5, 127.0);
        var values = List.of(
                new WeatherDatum(WeatherSource.OBSERVATION, GRID, WeatherField.PRECIPITATION_AMOUNT,
                        START, ISSUE, exact),
                new WeatherDatum(WeatherSource.SHORT, GRID, WeatherField.PRECIPITATION_AMOUNT,
                        START, ISSUE, range),
                new WeatherDatum(WeatherSource.AIR, "중구", WeatherField.PM10, START, ISSUE, pollutant),
                new WeatherDatum(WeatherSource.SUN, "37.5,127.0", WeatherField.SUNRISE, START, ISSUE, sun),
                new WeatherDatum(WeatherSource.SHORT, GRID, WeatherField.SKY, START, ISSUE, "clear"),
                new WeatherDatum(WeatherSource.SHORT, GRID, WeatherField.TEMPERATURE, START, ISSUE, 12.5));
        var query = weatherQuery(values);
        Set<String> locations = Set.of(GRID, "중구", "37.5,127.0");

        assertThat(store.findWeatherData(locations, START, END)).containsExactlyElementsOf(values);

        verify(query).setParameter("locations", locations);
        verify(query).setParameter("start", START);
        verify(query).setParameter("end", END);
    }

    @Test
    void bindsWeeklyGridAndDateWindowAndDeserializesDailyForecast() {
        var minimum = new WeatherDatum(WeatherSource.SHORT, GRID, WeatherField.MIN, START.plusHours(6), ISSUE, 4.5);
        var query = weatherQuery(List.of(minimum));

        assertThat(store.findWeeklyForecast(GRID, START, END)).containsExactly(minimum);

        verify(query).setParameter("grid", GRID);
        verify(query).setParameter("start", START);
        verify(query).setParameter("end", END);
    }

    @Test
    void bindsMidRangeCodesAndFreshnessWindow() {
        OffsetDateTime now = START.plusHours(12);
        var sky = new WeatherDatum(WeatherSource.MID_LAND, "11B00000", WeatherField.SKY, END, ISSUE, "cloudy");
        var query = weatherQuery(List.of(sky));

        assertThat(store.findMidRangeForecast("11B00000", null, END, END.plusDays(1), now)).containsExactly(sky);

        verify(query).setParameter("landCode", "11B00000");
        verify(query).setParameter("temperatureCode", null);
        verify(query).setParameter("start", END);
        verify(query).setParameter("end", END.plusDays(1));
        verify(query).setParameter("oldest", now.minusHours(24));
        verify(query).setParameter("now", now);
    }

    @Test
    void checksForecastEndAgainstTheCollectionKeyForThatRelease() {
        Query query = mock(Query.class, RETURNS_SELF);
        when(entityManager.createNativeQuery(anyString())).thenReturn(query);
        when(query.getSingleResult()).thenReturn(false, true);

        assertThat(store.endsBeforeDate(GRID, ISSUE, START)).isFalse();
        assertThat(store.endsBeforeDate(GRID, ISSUE, START)).isTrue();

        verify(query, times(2))
                .setParameter("key", new Request(WeatherSource.SHORT, GRID, ISSUE).key());
    }

    @Test
    void readsTheCollectionCooldownWhenAnAttemptExists() {
        Query query = mock(Query.class, RETURNS_SELF);
        when(entityManager.createNativeQuery(anyString(), eq(OffsetDateTime.class))).thenReturn(query);
        when(query.getResultList()).thenReturn(List.of()).thenReturn(List.of(START.plusMinutes(5)));

        assertThat(store.findNextAttemptTime("first-request")).isNull();
        assertThat(store.findNextAttemptTime("recent-request")).isEqualTo(START.plusMinutes(5));
        verify(query).setParameter("id", "first-request");
        verify(query).setParameter("id", "recent-request");
    }

    @Test
    void reportsExhaustedQuotaWhenNoReservationWasReturned() {
        Query query = mock(Query.class, RETURNS_SELF);
        when(entityManager.createNativeQuery(anyString(), eq(Integer.class))).thenReturn(query);
        when(query.getResultList()).thenReturn(List.of(1)).thenReturn(List.of());

        assertThat(store.tryReserveProviderCall("kma", START.toLocalDate(), 1)).isTrue();
        assertThat(store.tryReserveProviderCall("kma", START.toLocalDate(), 1)).isFalse();
        verify(query, times(2)).setParameter("provider", "kma");
        verify(query, times(2)).setParameter("date", START.toLocalDate());
        verify(query, times(2)).setParameter("limit", 1);
    }

    @Test
    void passesNoSuccessTimeForFailedAttempt() {
        Query query = mock(Query.class, RETURNS_SELF);
        when(entityManager.createNativeQuery(anyString())).thenReturn(query);

        store.recordCollectionAttempt("request", START, START.plusMinutes(5), true);
        store.recordCollectionAttempt("request", START.plusMinutes(5), START.plusMinutes(10), false);

        verify(query).setParameter("success", START);
        verify(query).setParameter("success", null);
        verify(query).setParameter("next", START.plusMinutes(10));
        verify(query, times(2)).executeUpdate();
    }

    @Test
    void recordsAnAttemptAndCompletesItUsingTheReturnedId() {
        Query start = mock(Query.class, RETURNS_SELF);
        Query finish = mock(Query.class, RETURNS_SELF);
        when(entityManager.createNativeQuery(anyString(), eq(Long.class))).thenReturn(start);
        when(entityManager.createNativeQuery(anyString())).thenReturn(finish);
        when(start.getSingleResult()).thenReturn(57L);

        long attempt = store.startCollectionAttempt(new Request(WeatherSource.SHORT, GRID, ISSUE), 12L, START);
        store.finishCollectionAttempt(attempt, "FAILURE", "TIMEOUT", START.plusSeconds(2));

        assertThat(attempt).isEqualTo(57L);
        verify(start).setParameter("provider", "kma");
        verify(start).setParameter("source", "SHORT");
        verify(start).setParameter("location", GRID);
        verify(start).setParameter("issued", ISSUE);
        verify(start).setParameter("retryOfAttemptId", 12L);
        verify(start).setParameter("startedAt", START);
        verify(finish).setParameter("id", 57L);
        verify(finish).setParameter("outcome", "FAILURE");
        verify(finish).setParameter("reason", "TIMEOUT");
        verify(finish).setParameter("finishedAt", START.plusSeconds(2));
        verify(finish).executeUpdate();
    }

    @SuppressWarnings("unchecked")
    private TypedQuery<WeatherValue> weatherQuery(List<WeatherDatum> values) {
        TypedQuery<WeatherValue> query = mock(TypedQuery.class, RETURNS_SELF);
        when(entityManager.createQuery(anyString(), eq(WeatherValue.class))).thenReturn(query);
        when(query.getResultList()).thenReturn(values.stream().map(this::weatherValue).toList());
        return query;
    }

    private WeatherValue weatherValue(WeatherDatum datum) {
        var row = BeanUtils.instantiateClass(WeatherValue.class);
        ReflectionTestUtils.setField(row, "source", datum.source().name());
        ReflectionTestUtils.setField(row, "location", datum.location());
        ReflectionTestUtils.setField(row, "field", datum.field().name());
        ReflectionTestUtils.setField(row, "target", datum.target().withOffsetSameInstant(ZoneOffset.UTC));
        ReflectionTestUtils.setField(row, "issued", datum.issued().withOffsetSameInstant(ZoneOffset.UTC));
        ReflectionTestUtils.setField(row, "payload", mapper.writeValueAsString(datum.value()));
        return row;
    }
}
