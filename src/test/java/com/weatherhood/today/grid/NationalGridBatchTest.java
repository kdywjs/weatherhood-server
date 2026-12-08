package com.weatherhood.today.grid;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.today.exception.WeatherProviderException;
import com.weatherhood.today.service.WeatherCollector;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class NationalGridBatchTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-01T23:12:00+09:00");
    private final GridChartStore store = mock(GridChartStore.class);
    private final GridChartClient client = mock(GridChartClient.class);
    private final Clock clock = Clock.fixed(NOW.toInstant(), NOW.getOffset());
    private final WeatherCollector collector = new WeatherCollector(null, null, null, 1000, 500, 10000);

    @Test
    void requiresExplicitBudgetAndRequestHeadroom() {
        assertThatThrownBy(() -> new NationalGridBatch(store, client, collector, clock, 10, 1, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NationalGridBatch(store, client, collector, clock, 1000, 501, 500))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void doesNotStartHttpAgainstThePreviousKoreanDaysReservation() {
        var chart = new GridChart(NOW.minusDays(1), NOW, GridChart.Element.TMP);
        var claim = new GridChartStore.Claim(chart, UUID.randomUUID(), NOW.minusDays(1));
        when(store.claimNextChart(NOW, 135, 500)).thenReturn(Optional.of(claim));
        new NationalGridBatch(store, client, collector, clock, 1000, 135, 500).pollCharts();
        verifyNoInteractions(client);
        verify(store).finishChart(claim, Map.of(), NOW, "DATE_CHANGED", NOW);
    }

    @Test
    void recordsValidDataAndBlocksFurtherCallsAfterProductFailure() {
        var chart = new GridChart(NOW.minusMinutes(12), NOW.plusMinutes(48), GridChart.Element.TMP);
        var claim = new GridChartStore.Claim(chart, UUID.randomUUID(), NOW);
        var cells = List.of(new GridChartStore.Cell(61, 125));
        var payloads = Map.<String, Object>of("61,125", 0.0);
        when(store.claimNextChart(NOW, 135, 500)).thenReturn(Optional.of(claim));
        when(store.findMappedCells()).thenReturn(cells);
        when(client.fetchChart(chart, cells)).thenReturn(payloads)
                .thenThrow(new WeatherProviderException(WeatherProviderException.Reason.AUTHENTICATION, true, 86400));
        var batch = new NationalGridBatch(store, client, collector, clock, 1000, 135, 500);
        batch.startWorker();
        batch.stopWorker();
        batch.pollCharts();
        verify(store).finishChart(claim, payloads, NOW, "", NOW.plusSeconds(8));
        batch.pollCharts();
        verify(store).finishChart(claim, Map.of(), NOW, "AUTHENTICATION", NOW.plusDays(1));
        when(store.findMappedCells()).thenThrow(new IllegalStateException());
        batch.pollCharts();
    }

    @Test
    void respectsProviderBackoffWhileRecordingThrottling() {
        var chart = new GridChart(NOW.minusMinutes(12), NOW.plusMinutes(48), GridChart.Element.TMP);
        var claim = new GridChartStore.Claim(chart, UUID.randomUUID(), NOW);
        when(store.claimNextChart(NOW, 410, 700)).thenReturn(Optional.of(claim));
        when(store.findMappedCells()).thenReturn(List.of());
        when(client.fetchChart(chart, List.of())).thenThrow(
                new WeatherProviderException(WeatherProviderException.Reason.UNAVAILABLE, true, 300));
        new NationalGridBatch(store, client, collector, clock, 1000, 410, 300).pollCharts();
        verify(store).finishChart(claim, Map.of(), NOW, "THROTTLED", NOW.plusMinutes(5));
    }

    @Test
    void collectsWeeklyOnlyWhenTodayHasNoClaim() {
        var chart = new GridChart(NOW.minusMinutes(12), NOW.plusDays(1), GridChart.Element.POP);
        var claim = new GridChartStore.Claim(chart, UUID.randomUUID(), NOW);
        when(store.claimNextChart(NOW, 270, 500)).thenReturn(Optional.empty());
        when(store.claimNextWeeklyChart(NOW, 1000, 500, 270)).thenReturn(Optional.of(claim));
        when(store.findMappedCells()).thenReturn(List.of());
        when(client.fetchChart(chart, List.of())).thenReturn(Map.of());
        var batch = new NationalGridBatch(store, client, collector, clock, 1000, 270, 500);
        ReflectionTestUtils.setField(batch, "weeklyEnabled", true);
        batch.pollCharts();
        verify(store).claimNextWeeklyChart(NOW, 1000, 500, 270);
        verify(store).finishChart(claim, Map.of(), NOW, "NO_DATA", NOW.plusSeconds(8));
    }
}
