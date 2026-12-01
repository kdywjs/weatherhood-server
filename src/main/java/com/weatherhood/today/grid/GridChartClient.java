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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 전국 격자 한 면을 읽는다. 오류에 키가 포함된 주소나 공급 본문을 남기지 않는다. */
@Component
class GridChartClient {
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("uuuuMMddHH");
    private static final int WIDTH = 149;
    private static final int HEIGHT = 253;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final String endpoint;
    private final String key;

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
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(4)).GET().build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status == 401 || status == 403) {
                throw new WeatherProviderException(Reason.AUTHENTICATION, true, 86400);
            }
            if (status != 200) {
                long delay = HttpWeatherProvider.parseRetryAfterSeconds(
                        response.headers().firstValue("Retry-After").orElse(""));
                throw new WeatherProviderException(Reason.UNAVAILABLE, true, delay);
            }
            return parseCells(chart, cells, response.body());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new WeatherProviderException(Reason.INTERRUPTED, true, 300);
        } catch (IOException exception) {
            throw new WeatherProviderException(Reason.UNAVAILABLE, true, 300);
        }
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
