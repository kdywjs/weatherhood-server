package com.weatherhood.weekly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.weatherhood.TestcontainersConfiguration;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.repository.WeatherStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Verifies the weekly pipeline and the seeded mid-range mappings against PostgreSQL. */
@Import(TestcontainersConfiguration.class)
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WeeklyMidRangeIntegrationTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-29T17:30:00+09:00");
    private static final String MID_DATE = "2026-12-03";
    private static final AtomicBoolean FORBIDDEN = new AtomicBoolean();
    private static final ConcurrentLinkedQueue<String> MIDDLE_QUERIES = new ConcurrentLinkedQueue<>();
    private static final HttpServer PROVIDER = createProvider();

    @MockitoBean
    Clock clock;
    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    WeatherStore store;
    @Autowired
    JsonMapper json;

    @DynamicPropertySource
    static void supplierProperties(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + PROVIDER.getAddress().getPort();
        registry.add("weather.kma-url", () -> base + "/short/");
        registry.add("weather.kma-mid-url", () -> base + "/mid/");
        registry.add("KMA_API_HUB_KEY", () -> "stub-key");
    }

    @AfterAll
    static void stopProvider() {
        PROVIDER.stop(0);
    }

    @Test
    void collectsAndReusesRealHttpPayloadsAndRetainsShortForecastWhenMidRangeIsForbidden() throws Exception {
        String ansan = regionId("4127151000");
        when(clock.instant()).thenReturn(NOW.toInstant());
        try (var client = HttpClient.newHttpClient()) {
            var first = weekly(client, ansan);
            var day = findDay(first, MID_DATE);
            assertThat(day.path("temperatureMinC").asDouble()).isZero();
            assertThat(day.path("temperatureMaxC").asDouble()).isEqualTo(15);
            assertThat(day.at("/morning/forecastAt").asString()).isEqualTo(MID_DATE + "T09:00:00+09:00");
            assertThat(day.at("/morning/precipitationType").isNull()).isTrue();
            assertThat(day.at("/afternoon/forecastAt").isNull()).isTrue();
            assertThat(day.at("/afternoon/sky").asString()).isEqualTo("clear");
            assertThat(day.at("/afternoon/precipitationType").isNull()).isTrue();
            var midOnlyDay = findDay(first, "2026-12-04");
            assertThat(midOnlyDay.path("temperatureMinC").asDouble()).isEqualTo(6);
            assertThat(midOnlyDay.path("temperatureMaxC").asDouble()).isEqualTo(14);
            assertThat(midOnlyDay.at("/morning/forecastAt").isNull()).isTrue();
            assertThat(midOnlyDay.at("/morning/sky").asString()).isEqualTo("cloudy");
            assertThat(MIDDLE_QUERIES).hasSize(2).allMatch(query -> query.contains("tmFc=202611281800"));
            assertThat(MIDDLE_QUERIES).anyMatch(query -> query.contains("getMidLandFcst")
                    && query.contains("regId=11B00000")).anyMatch(query -> query.contains("getMidTa")
                    && query.contains("regId=11B20203"));

            var target = OffsetDateTime.parse(MID_DATE + "T00:00:00+09:00");
            store.saveWeatherData(List.of(new WeatherDatum(WeatherSource.MID_TEMP, "11B20203", WeatherField.MAX,
                    target, NOW.minusDays(2), 77.0)), NOW);
            assertThat(store.findWeatherData(Set.of("11B20203", "11B00000"), target, target.plusDays(1))).isEmpty();
            assertThat(findDay(weekly(client, ansan), MID_DATE).path("temperatureMaxC").asDouble()).isEqualTo(15);
            assertThat(MIDDLE_QUERIES).hasSize(2);

            FORBIDDEN.set(true);
            // A new Korean date uses a different mid-range publication while the first snapshot still covers the target.
            when(clock.instant()).thenReturn(NOW.plusDays(1).toInstant());
            var fallback = weekly(client, ansan);
            assertThat(findDay(fallback, MID_DATE).path("temperatureMinC").asDouble()).isZero();
            assertThat(findDay(fallback, MID_DATE).path("temperatureMaxC").asDouble()).isEqualTo(15);
            await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> assertThat(
                    jdbc.sql("select count(*) from weather_collection_attempt where failure_reason='AUTHENTICATION'"
                            + " and source in ('MID_LAND', 'MID_TEMP')").query(Long.class).single()).isEqualTo(2));

            var other = weekly(client, regionId("1168058000"));
            var cachedMorning = findDay(other, MID_DATE).path("morning");
            assertThat(cachedMorning.path("sky").asString()).isEqualTo("cloudy");
            assertThat(cachedMorning.path("forecastAt").isNull()).isTrue();
            await().atMost(Duration.ofSeconds(8)).untilAsserted(() ->
                    assertThat(findDay(weekly(client, regionId("1168058000")), MID_DATE)
                            .at("/morning/sky").asString()).isEqualTo("clear"));
            assertThat(MIDDLE_QUERIES).hasSize(4);
        }
    }

    @Test
    void mapsVerifiedTemperatureRegionsAndRetainsLandAndUnresolvedRegions() {
        assertThat(jdbc.sql("select count(distinct mid_land_code) from weather_region").query(Integer.class).single())
                .isEqualTo(10);
        assertThat(jdbc.sql("select count(*) from weather_region where mid_land_code is not null")
                .query(Integer.class).single()).isEqualTo(3557);
        assertThat(jdbc.sql("select count(*) from weather_region where mid_temperature_code is not null")
                .query(Integer.class).single()).isEqualTo(3473);
        assertThat(jdbc.sql("select count(distinct mid_temperature_code) from weather_region")
                .query(Integer.class).single()).isEqualTo(161);

        assertThat(jdbc.sql("select admin_code from weather_region where mid_land_code is null")
                .query(String.class).list()).containsExactlyInAnyOrder(
                "2871042000", "2872033000", "2872034000", "2872038000",
                "4794025000", "4794031000", "4794032000", "4794033000");

        assertThat(jdbc.sql("""
                select admin_code, mid_temperature_code
                from weather_region
                where admin_code in (:codes)
                """).param("codes", List.of(
                "1221052500", "4161051000", "5182025000", "4882025000", "3611025000",
                "2671025000", "2771025000", "3171025300", "1287025300", "4794025000", "5011032000",
                "1287036000", "1215035000", "2872035000", "4374033500", "5176038000", "5013025900",
                "2772025000", "2872033000", "4794033000", "4127151000"))
                .query((row, rowNumber) -> tuple(row.getString("admin_code"), row.getString("mid_temperature_code")))
                .list()).containsExactlyInAnyOrder(
                tuple("1221052500", "11F20501"),
                tuple("4161051000", "11B20702"),
                tuple("5182025000", "11D20402"),
                tuple("4882025000", "11H20404"),
                tuple("3611025000", "11C20404"),
                tuple("2671025000", "11H20201"),
                tuple("2771025000", "11H10701"),
                tuple("3171025300", "11H20101"),
                tuple("1287025300", "21F20803"),
                tuple("4794025000", "11E00101"),
                tuple("5011032000", "11G00800"),
                tuple("1287036000", null),
                tuple("1215035000", null),
                tuple("2872035000", null),
                tuple("4374033500", null),
                tuple("5176038000", null),
                tuple("5013025900", null),
                tuple("2772025000", "11H10707"),
                tuple("2872033000", "11A00101"),
                tuple("4794033000", "11E00102"),
                tuple("4127151000", "11B20203"));
    }

    private String regionId(String adminCode) {
        return jdbc.sql("select id from weather_region where admin_code=:code").param("code", adminCode)
                .query(String.class).single();
    }

    private JsonNode weekly(HttpClient client, String id) throws Exception {
        var uri = URI.create("http://localhost:" + port + "/api/v1/weather/weekly?regionId=" + id);
        var response = client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).at("/data/daily");
    }

    private static JsonNode findDay(JsonNode days, String date) {
        for (var day : days) {
            if (day.path("date").asString().equals(date)) {
                return day;
            }
        }
        throw new AssertionError("Weekly date missing: " + date);
    }

    private static HttpServer createProvider() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/short/getVilageFcst", WeeklyMidRangeIntegrationTest::sendShort);
            server.createContext("/mid/getMidLandFcst", exchange -> sendMid(exchange, """
                    {"regId":"11B00000","wf5Am":"흐림","wf5Pm":"맑음","rnSt5Am":30,"rnSt5Pm":10,
                    "wf6Am":"흐림","wf6Pm":"흐림","wf7Am":"흐림","wf7Pm":"흐림","wf8":"흐림","wf9":"흐리고 비"}
                    """));
            server.createContext("/mid/getMidTa", exchange -> sendMid(exchange, """
                    {"regId":"11B20203","taMin5":7,"taMax5":15,"taMin6":6,"taMax6":14,
                    "taMin7":5,"taMax7":12,"taMin8":5,"taMax8":13,"taMin9":5,"taMax9":11,"taMin10":3,"taMax10":9}
                    """));
            server.start();
            return server;
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static void sendMid(HttpExchange exchange, String item) throws IOException {
        MIDDLE_QUERIES.add(exchange.getRequestURI().toString());
        if (FORBIDDEN.get()) {
            send(exchange, 403, "{\"code\":403}");
        } else {
            send(exchange, 200, envelope(item, 1));
        }
    }

    private static void sendShort(HttpExchange exchange) throws IOException {
        var params = JsonMapper.builder().build().createObjectNode();
        for (String pair : exchange.getRequestURI().getRawQuery().split("&")) {
            var entry = pair.split("=", 2);
            params.put(entry[0], entry[1]);
        }
        var baseDate = params.path("base_date").asString();
        var baseTime = params.path("base_time").asString();
        var formatter = DateTimeFormatter.BASIC_ISO_DATE;
        var date = OffsetDateTime.parse(MID_DATE + "T09:00:00+09:00").toLocalDate().format(formatter);
        String items = """
                {"baseDate":"%1$s","baseTime":"%2$s","category":"TMN",
                "fcstDate":"%3$s","fcstTime":"0900","fcstValue":"0"},
                {"baseDate":"%1$s","baseTime":"%2$s","category":"SKY",
                "fcstDate":"%3$s","fcstTime":"0900","fcstValue":"1"}
                """.formatted(baseDate, baseTime, date);
        send(exchange, 200, envelope(items, 2));
    }

    private static String envelope(String items, int count) {
        return """
                {"response":{"header":{"resultCode":"00"},"body":{"totalCount":%d,"items":{"item":[%s]}}}}
                """.formatted(count, items);
    }

    private static void send(HttpExchange exchange, int status, String content) throws IOException {
        byte[] body = content.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }
}
