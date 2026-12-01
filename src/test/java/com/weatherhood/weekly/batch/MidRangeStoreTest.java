package com.weatherhood.weekly.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.client.WeatherProvider.Result;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.repository.WeatherStore;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

class MidRangeStoreTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-01T14:00:00+09:00");
    private static final Request REQUEST = new Request(WeatherSource.MID_TEMP, "site", NOW.minusHours(20));
    private final JdbcClient jdbc = mock(JdbcClient.class);
    private final JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
    private final JdbcClient.MappedQuerySpec<Boolean> booleans = mock(JdbcClient.MappedQuerySpec.class);
    private final JdbcClient.MappedQuerySpec<UUID> owners = mock(JdbcClient.MappedQuerySpec.class);
    private final JdbcClient.MappedQuerySpec<String> products = mock(JdbcClient.MappedQuerySpec.class);
    private final JdbcClient.MappedQuerySpec<Request> requests = mock(JdbcClient.MappedQuerySpec.class);
    private final WeatherStore weather = mock(WeatherStore.class);
    private final MidRangeStore store = new MidRangeStore(jdbc, weather);

    @BeforeEach
    void setup() {
        when(jdbc.sql(anyString())).thenReturn(statement);
        when(statement.query(Boolean.class)).thenReturn(booleans);
        when(statement.query(UUID.class)).thenReturn(owners);
        when(statement.query(String.class)).thenReturn(products);
        when(statement.query(org.mockito.ArgumentMatchers.<RowMapper<Request>>any())).thenReturn(requests);
        when(booleans.single()).thenReturn(true);
        when(weather.tryReserveProviderCall(anyString(), any(), anyInt())).thenReturn(true);
        when(weather.tryReserveKmaBatchCall(any(), anyInt(), anyInt(), anyInt(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(true);
    }

    @Test
    void findsCandidateOnlyWhenExistingRequestIsDue() {
        when(requests.list()).thenReturn(List.of(REQUEST));
        when(weather.findNextAttemptTime(REQUEST.key())).thenReturn(NOW.plusMinutes(1), NOW);
        assertThat(store.findNext(REQUEST.release(), NOW)).isEmpty();
        assertThat(store.findNext(REQUEST.release(), NOW)).contains(REQUEST);
    }

    @Test
    void claimsOnlyEligibleAndReservedRequests() {
        when(booleans.single()).thenReturn(false, true, false, true, true, true, true);
        assertThat(store.claim(REQUEST, NOW, false, 1000, 500)).isEmpty();
        assertThat(store.claim(REQUEST, NOW, false, 1000, 500)).isEmpty();
        when(weather.tryReserveProviderCall(anyString(), any(), anyInt())).thenReturn(false, true);
        assertThat(store.claim(REQUEST, NOW, false, 1000, 500)).isEmpty();
        assertThat(store.claim(REQUEST, NOW, false, 1000, 500)).isPresent();
        when(booleans.single()).thenReturn(true);
        assertThat(store.claim(REQUEST, NOW, true, 1000, 500)).isPresent();
    }

    @Test
    void fencesAndRecordsCompletePartialAndAuthentication() {
        var claim = new MidRangeStore.Claim(REQUEST, UUID.randomUUID());
        when(owners.optional()).thenReturn(Optional.empty(), Optional.of(claim.owner()));
        assertThat(store.finish(claim, null, NOW, "TIMEOUT", 300, false)).isFalse();
        var result = new Result(List.of(), true);
        assertThat(store.finish(claim, result, NOW, "", 300, false)).isTrue();
        verify(weather).saveWeatherData(result.values(), NOW);
        assertThat(store.finish(claim, new Result(List.of(), false), NOW, "", 0, false)).isTrue();
        assertThat(store.finish(claim, null, NOW, "AUTHENTICATION", 600, true)).isTrue();
        verify(weather).recordCollectionAttempt(REQUEST.key(), NOW, NOW.plusMinutes(10), false);
    }
}
