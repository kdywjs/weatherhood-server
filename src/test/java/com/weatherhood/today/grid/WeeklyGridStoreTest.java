package com.weatherhood.today.grid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.weatherhood.today.repository.WeatherStore;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

class WeeklyGridStoreTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-02T08:12:00+09:00");

    @Test
    void reservesWeeklyAfterCheckingWorkerAndSharedBudget() {
        var jdbc = mock(JdbcClient.class);
        var weather = mock(WeatherStore.class);
        var slot = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        var count = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        var charts = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        var pending = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        var cells = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        var write = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        var slotRows = mock(JdbcClient.MappedQuerySpec.class);
        var countRows = mock(JdbcClient.MappedQuerySpec.class);
        var chartRows = mock(JdbcClient.MappedQuerySpec.class);
        var pendingRows = mock(JdbcClient.MappedQuerySpec.class);
        var cellRows = mock(JdbcClient.MappedQuerySpec.class);
        when(jdbc.sql(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.contains("select owner is not null")) {
                return slot;
            }
            if (sql.contains("select short_calls")) {
                return count;
            }
            if (sql.contains("select issued,target,field,attempts")) {
                return charts;
            }
            if (sql.contains("select count(*) from plan")) {
                return pending;
            }
            if (sql.contains("select distinct nx,ny")) {
                return cells;
            }
            return write;
        });
        doReturn(slotRows).when(slot).query(any(RowMapper.class));
        doReturn(countRows).when(count).query(Integer.class);
        doReturn(chartRows).when(charts).query(any(RowMapper.class));
        doReturn(pendingRows).when(pending).query(Integer.class);
        doReturn(cellRows).when(cells).query(GridChartStore.Cell.class);
        when(slotRows.optional()).thenReturn(Optional.of(new Object[]{false, 0}));
        when(countRows.optional()).thenReturn(Optional.of(0));
        when(chartRows.list()).thenReturn(List.of());
        when(pendingRows.single()).thenReturn(0);
        when(cellRows.list()).thenReturn(List.of(new GridChartStore.Cell(61, 125)));
        when(weather.tryReserveKmaBatchCall(NOW.toLocalDate(), 1000, 500, 270, true)).thenReturn(true);
        var store = new GridChartStore(jdbc, weather, new JsonMapper(), 1000);

        var claim = store.claimNextWeeklyChart(NOW, 1000, 500, 270);

        assertThat(claim).isPresent();
        assertThat(claim.orElseThrow().chart().element()).isEqualTo(GridChart.Element.TMN);

        when(slotRows.optional()).thenReturn(Optional.empty());
        assertThat(store.claimNextWeeklyChart(NOW, 1000, 500, 270)).isEmpty();
        when(slotRows.optional()).thenReturn(Optional.of(new Object[]{true, 0}));
        when(countRows.optional()).thenReturn(Optional.of(87));
        assertThat(store.claimNextWeeklyChart(NOW, 1000, 500, 270)).isEmpty();
        when(countRows.optional()).thenReturn(Optional.of(0));
        when(pendingRows.single()).thenReturn(222);
        assertThat(store.claimNextWeeklyChart(NOW, 1000, 500, 270)).isEmpty();
        when(pendingRows.single()).thenReturn(0);
        when(cellRows.list()).thenReturn(List.of());
        assertThat(store.claimNextWeeklyChart(NOW, 1000, 500, 270)).isEmpty();
        when(cellRows.list()).thenReturn(List.of(new GridChartStore.Cell(61, 125)));
        when(weather.tryReserveKmaBatchCall(NOW.toLocalDate(), 1000, 500, 270, true)).thenReturn(false);
        assertThat(store.claimNextWeeklyChart(NOW, 1000, 500, 270)).isEmpty();
    }
}
