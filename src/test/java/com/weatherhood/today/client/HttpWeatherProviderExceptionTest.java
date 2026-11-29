package com.weatherhood.today.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.exception.WeatherProviderException.Reason;
import com.weatherhood.today.exception.WeatherProviderException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class HttpWeatherProviderExceptionTest {
    private static final WeatherProvider.Request REQUEST = new WeatherProvider.Request(
            WeatherSource.AIR, "테스트측정소", OffsetDateTime.parse("2026-11-15T12:00:00+09:00"));

    @Test
    void missingKeyProducesAuthenticationFailure() {
        var provider = new HttpWeatherProvider(JsonMapper.builder().build(), "", "", "", "",
                "", new KasiSunTimesClient("", ""));

        assertThatThrownBy(() -> provider.fetchWeatherData(REQUEST))
                .isInstanceOfSatisfying(WeatherProviderException.class, exception -> {
                    assertThat(exception.reason()).isEqualTo(Reason.AUTHENTICATION);
                    assertThat(exception.isProviderWide()).isTrue();
                });
    }

    @Tag("integration")
    @Test
    void malformedJsonIsAProviderResponseFailure() throws Exception {
        assertProviderFailure(200, "invalid-json", Reason.INVALID_RESPONSE);
    }

    @Tag("integration")
    @Test
    void unauthorizedResponseDoesNotExposeItsBodyOrKey(CapturedOutput output) throws Exception {
        assertProviderFailure(401, "private-provider-body", Reason.AUTHENTICATION);
        assertThat(output.getAll()).contains("httpStatus=401", "reason=AUTHENTICATION")
                .doesNotContain("private-provider-body", "test-key", "serviceKey=");
    }

    @Tag("integration")
    @Test
    void noDataResponseRecordsProviderCode(CapturedOutput output) throws Exception {
        assertProviderFailure(200, """
                {"response":{"header":{"resultCode":"03","resultMsg":"private-provider-message"}}}
                """, Reason.UNAVAILABLE);
        assertThat(output.getAll()).contains("httpStatus=200 resultCode=03")
                .doesNotContain("private-provider-message", "test-key");
    }

    @Tag("integration")
    @Test
    void singleRequestTimeoutDoesNotBlockOtherRegions(CapturedOutput output) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Thread.sleep(2200);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            var provider = new HttpWeatherProvider(JsonMapper.builder().build(), "test-key", "test-key", url, url,
                    "", new KasiSunTimesClient("test-key", url));
            assertThatThrownBy(() -> provider.fetchWeatherData(REQUEST))
                    .isInstanceOfSatisfying(WeatherProviderException.class, exception -> {
                        assertThat(exception.reason()).isEqualTo(Reason.TIMEOUT);
                        assertThat(exception.isProviderWide()).isFalse();
                        assertThat(exception.retryAfterSeconds()).isEqualTo(300);
                    });
            assertThat(output.getAll()).contains("reason=TIMEOUT", "elapsedMs=", "httpStatus=0");
        } finally {
            server.stop(0);
        }
    }

    @Tag("integration")
    @Test
    void shortForecastAcceptsResponseAfterTwoSeconds() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Thread.sleep(2300);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            byte[] body = """
                    {"response":{"header":{"resultCode":"00"},"body":{"totalCount":1,"items":{"item":[
                    {"baseDate":"20261115","baseTime":"1100","category":"TMP","fcstDate":"20261116",
                     "fcstTime":"1200","fcstValue":"12"}]}}}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var response = exchange.getResponseBody()) {
                response.write(body);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            var provider = new HttpWeatherProvider(JsonMapper.builder().build(), "test-key", "", url, "",
                    "", new KasiSunTimesClient("", ""));
            var request = new WeatherProvider.Request(WeatherSource.SHORT, "58,121",
                    OffsetDateTime.parse("2026-11-15T11:00:00+09:00"));
            assertThat(request.timeoutSeconds()).isEqualTo(4);
            assertThat(provider.fetchWeatherData(request).complete()).isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Tag("integration")
    @Test
    void kmaRequestUsesEightDigitLocalDateWithoutOffset() throws Exception {
        var query = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            query.set(exchange.getRequestURI().getRawQuery());
            byte[] body = """
                    {"response":{"header":{"resultCode":"00"},"body":{"totalCount":1,"items":{"item":[
                    {"baseDate":"20261117","baseTime":"1600","category":"T1H","obsrValue":"12.3"}
                    ]}}}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var response = exchange.getResponseBody()) {
                response.write(body);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            var provider = new HttpWeatherProvider(JsonMapper.builder().build(), "test-key", "", url, "",
                    "", new KasiSunTimesClient("", ""));
            var request = new WeatherProvider.Request(WeatherSource.OBSERVATION, "60,127",
                    OffsetDateTime.parse("2026-11-17T16:00:00+09:00"));
            var result = provider.fetchWeatherData(request);
            assertThat(query.get()).contains("base_date=20261117&base_time=1600").doesNotContain("%2B0900");
            assertThat(result.values()).hasSize(1);
            assertThat(result.values().getFirst().value()).isEqualTo(12.3);
        } finally {
            server.stop(0);
        }
    }

    private void assertProviderFailure(int status, String body, Reason expectedReason) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (var response = exchange.getResponseBody()) {
                response.write(bytes);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            var provider = new HttpWeatherProvider(JsonMapper.builder().build(), "test-key", "test-key", url, url,
                    "", new KasiSunTimesClient("test-key", url));

            assertThatThrownBy(() -> provider.fetchWeatherData(REQUEST))
                    .isInstanceOfSatisfying(WeatherProviderException.class, exception -> {
                        assertThat(exception.reason()).isEqualTo(expectedReason);
                        assertThat(exception.getMessage()).doesNotContain(body, "test-key", url);
                        assertThat(exception.getCause()).isNull();
                    });
        } finally {
            server.stop(0);
        }
    }
}
