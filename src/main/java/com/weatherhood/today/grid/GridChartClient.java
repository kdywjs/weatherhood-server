package com.weatherhood.today.grid;

import com.weatherhood.today.client.HttpWeatherProvider;
import com.weatherhood.today.client.WeatherNormalizer;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.exception.WeatherProviderException;
import com.weatherhood.today.exception.WeatherProviderException.Reason;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 전국 격자 한 면을 읽는다. 오류에 키가 포함된 주소나 공급 본문을 남기지 않는다. */
@Component
class GridChartClient {
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("uuuuMMddHH");
    private static final int WIDTH = 149;
    private static final int HEIGHT = 253;
    private static final Logger LOG = LoggerFactory.getLogger(GridChartClient.class);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final String endpoint;
    private final String key;
    @Value("${weather.grid.timeout-seconds:8}")
    private long timeoutSeconds = 8;

    GridChartClient(@Value("${weather.grid-url:https://apihub.kma.go.kr/api/typ01/cgi-bin/url/nph-dfs_shrt_grd}")
                    String endpoint, @Value("${KMA_API_HUB_KEY:}") String key) {
        this.endpoint = endpoint;
        this.key = key;
    }

    Map<String, Object> fetchChart(GridChart chart, List<GridChartStore.Cell> cells) {
        if (key.isBlank()) {
            throw new WeatherProviderException(Reason.AUTHENTICATION, true, 86400);
        }
        var uri = URI.create(endpoint + "?tmfc=" + HOUR.format(chart.issued()) + "&tmef=" + HOUR.format(chart.target())
                + "&vars=" + chart.element() + "&disp=0&authKey=" + URLEncoder.encode(key, StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(timeoutSeconds)).GET().build();
        long started = System.nanoTime();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status != 200) {
                LOG.warn("Grid request failed chart={} httpStatus={} elapsedMs={}", chart, status, elapsedMs(started));
            }
            if (status == 401 || status == 403) {
                throw new WeatherProviderException(Reason.AUTHENTICATION, true, 86400);
            }
            if (status != 200) {
                var retryAfter = response.headers().firstValue("Retry-After");
                long delay = status == 429 || retryAfter.isPresent()
                        ? HttpWeatherProvider.parseRetryAfterSeconds(retryAfter.orElse("")) : 8L;
                throw new WeatherProviderException(Reason.UNAVAILABLE, status == 429 || retryAfter.isPresent(), delay);
            }
            return parseCells(chart, cells, response.body());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new WeatherProviderException(Reason.INTERRUPTED, true, 300);
        } catch (HttpTimeoutException exception) {
            LOG.warn("Grid request timed out chart={} elapsedMs={} timeoutSeconds={}",
                    chart, elapsedMs(started), timeoutSeconds);
            throw new WeatherProviderException(Reason.TIMEOUT, false, 8);
        } catch (IOException exception) {
            LOG.warn("Grid transport failed chart={} type={} elapsedMs={}",
                    chart, exception.getClass().getSimpleName(), elapsedMs(started));
            throw new WeatherProviderException(Reason.UNAVAILABLE, false, 8);
        }
    }

    private static long elapsedMs(long started) {
        return Duration.ofNanos(System.nanoTime() - started).toMillis();
    }

    static Map<String, Object> parseCells(GridChart chart, List<GridChartStore.Cell> cells, String body) {
        String csv = body.strip();
        if (csv.endsWith(",")) {
            csv = csv.substring(0, csv.length() - 1);
        }
        String[] tokens = csv.split(",", -1);
        if (tokens.length != WIDTH * HEIGHT) {
            throw new WeatherProviderException(Reason.INVALID_RESPONSE, true, 300);
        }
        var values = new HashMap<String, Object>();
        for (var cell : cells) {
            int index = (cell.ny() - 1) * WIDTH + cell.nx() - 1;
            Double number = WeatherNormalizer.parseNumberInRange(tokens[index].strip(), -100, 100);
            if (number == null || number == -99) {
                continue;
            }
            String raw = number == Math.rint(number) ? Integer.toString(number.intValue()) : number.toString();
            Object value = WeatherNormalizer.normalizeValue(WeatherSource.SHORT, chart.element().field, raw,
                    chart.target());
            if (value != null) {
                values.put(cell.location(), value);
            }
        }
        return values;
    }
}
