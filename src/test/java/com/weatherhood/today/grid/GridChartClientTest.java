package com.weatherhood.today.grid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.weatherhood.today.client.StubWeatherHttp;
import com.weatherhood.today.exception.WeatherProviderException;
import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GridChartClientTest {
    private static final OffsetDateTime ISSUED = OffsetDateTime.parse("2026-12-01T23:00:00+09:00");
    private static final GridChartStore.Cell SEOLLEUNG = new GridChartStore.Cell(61, 125);
    private final StubWeatherHttp http = new StubWeatherHttp();

    @Test
    void requestsOneChartAndMapsOnlyValidCellsIncludingZeroAndBoundaries() throws Exception {
        String[] tokens = new String[149 * 253];
        Arrays.fill(tokens, "-99.0");
        tokens[0] = " -3.5";
        tokens[18536] = "\n0.0";
        tokens[tokens.length - 1] = "1.5";
        var cells = List.of(new GridChartStore.Cell(1, 1), SEOLLEUNG, new GridChartStore.Cell(149, 253),
                new GridChartStore.Cell(60, 127));
        var client = http.constructClient(() -> new GridChartClient("https://stub/grid", "key +"));
        http.respond(200, String.join(",", tokens) + ",\n", Map.of());
        assertThat(client.fetchChart(chart(GridChart.Element.TMP), cells))
                .containsExactlyInAnyOrderEntriesOf(Map.of("1,1", -3.5, "61,125", 0.0, "149,253", 1.5));
        var request = http.sentRequest();
        assertThat(request.timeout()).hasValue(java.time.Duration.ofSeconds(8));
        assertThat(request.uri().getRawQuery())
                .isEqualTo("tmfc=2026120123&tmef=2026120200&vars=TMP&disp=0&authKey=key+%2B");
    }

    @Test
    void keepsMissingCategorySeparateFromZeroAndRejectsIncompleteFrames() {
        String[] values = new String[149 * 253];
        Arrays.fill(values, "bogus");
        values[18536] = "0.0";
        var cells = List.of(SEOLLEUNG, new GridChartStore.Cell(60, 127));
        var csv = String.join(",", values);
        assertThat(GridChartClient.parseCells(chart(GridChart.Element.PTY), cells, csv))
                .containsExactlyEntriesOf(Map.of("61,125", "none"));
        assertThat(GridChartClient.parseCells(chart(GridChart.Element.SKY), cells, csv)).isEmpty();
        values[18536] = "3.0";
        assertThat(GridChartClient.parseCells(chart(GridChart.Element.SKY), cells, String.join(",", values)))
                .containsExactlyEntriesOf(Map.of("61,125", "partly_cloudy"));
        assertThatThrownBy(() -> GridChartClient.parseCells(chart(GridChart.Element.TMP), cells, "1,2"))
                .isInstanceOf(WeatherProviderException.class);
    }

    @Test
    void normalizesProbabilityAndDailyTemperaturesWithTheirOwnRanges() {
        String[] values = new String[149 * 253];
        Arrays.fill(values, "-999.0");
        values[18536] = "100.0";
        var cells = List.of(SEOLLEUNG);
        assertThat(GridChartClient.parseCells(chart(GridChart.Element.POP), cells, String.join(",", values)))
                .containsExactlyEntriesOf(Map.of("61,125", 100.0));
        assertThat(GridChartClient.parseCells(chart(GridChart.Element.TMX), cells, String.join(",", values)))
                .isEmpty();
        values[18536] = "-12.0";
        assertThat(GridChartClient.parseCells(chart(GridChart.Element.TMN), cells, String.join(",", values)))
                .containsExactlyEntriesOf(Map.of("61,125", -12.0));
    }

    @Test
    void suppressesDeniedThrottledAndInterruptedCallsWithoutLeakingTheUrl() throws Exception {
        var missing = http.constructClient(() -> new GridChartClient("https://stub/grid", ""));
        var chart = chart(GridChart.Element.TMP);
        assertThatThrownBy(() -> missing.fetchChart(chart, List.of())).hasMessageContaining("AUTHENTICATION");
        http.verifyNoRequests();

        var client = http.constructClient(() -> new GridChartClient("https://stub/grid", "secret"));
        http.respond(403, "secret", Map.of());
        assertThatThrownBy(() -> client.fetchChart(chart, List.of())).hasMessageContaining("AUTHENTICATION")
                .hasMessageNotContaining("secret");
        http.respond(429, "", Map.of("Retry-After", List.of("3600")));
        assertThatThrownBy(() -> client.fetchChart(chart, List.of())).isInstanceOfSatisfying(
                WeatherProviderException.class, problem -> assertThat(problem.retryAfterSeconds()).isEqualTo(3600));
        http.respond(504, "", Map.of());
        assertThatThrownBy(() -> client.fetchChart(chart, List.of())).isInstanceOfSatisfying(
                WeatherProviderException.class, problem -> {
                    assertThat(problem.reason()).isEqualTo(WeatherProviderException.Reason.UNAVAILABLE);
                    assertThat(problem.retryAfterSeconds()).isEqualTo(8);
                    assertThat(problem.isProviderWide()).isFalse();
                });
        http.failWith(new HttpTimeoutException("fixture"));
        assertThatThrownBy(() -> client.fetchChart(chart, List.of())).isInstanceOfSatisfying(
                WeatherProviderException.class,
                problem -> assertThat(problem.reason()).isEqualTo(WeatherProviderException.Reason.TIMEOUT));
        http.failWith(new IOException());
        assertThatThrownBy(() -> client.fetchChart(chart, List.of())).hasMessageContaining("UNAVAILABLE");
        http.failWith(new InterruptedException());
        try {
            assertThatThrownBy(() -> client.fetchChart(chart, List.of())).hasMessageContaining("INTERRUPTED");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private GridChart chart(GridChart.Element element) {
        return new GridChart(ISSUED, ISSUED.plusHours(1), element);
    }
}
