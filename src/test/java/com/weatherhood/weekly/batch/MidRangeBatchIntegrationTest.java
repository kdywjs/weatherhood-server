package com.weatherhood.weekly.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.weatherhood.TestcontainersConfiguration;
import com.weatherhood.today.client.WeatherProvider;
import com.weatherhood.today.client.WeatherProvider.Result;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.service.WeatherCollector;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@Import(TestcontainersConfiguration.class)
@Tag("integration")
@SpringBootTest
class MidRangeBatchIntegrationTest {
    @Autowired
    MidRangeStore store;
    @Autowired
    WeatherCollector collector;
    @Autowired
    JdbcClient jdbc;
    @MockitoBean
    WeatherProvider provider;

    @Test
    void collectsMappedProductBeforeAnyUserRequest() {
        var now = OffsetDateTime.parse("2026-12-01T14:00:00+09:00");
        var release = now.minusDays(1).withHour(18);
        when(provider.fetchWeatherData(any())).thenAnswer(invocation -> {
            WeatherProvider.Request request = invocation.getArgument(0);
            return new Result(List.of(new WeatherDatum(request.source(), request.location(), WeatherField.SKY,
                    release.plusDays(5).withHour(0), release, "WB01")), true);
        });
        var first = store.findNext(release, now).orElseThrow();
        collector.collectMidRangeBatch(first, now);
        assertThat(jdbc.sql("select count(*) from mid_range_job where outcome='COMPLETE'")
                .query(Integer.class).single()).isOne();
        assertThat(jdbc.sql("select count(*) from weather_value where source=:source")
                .param("source", first.source().name()).query(Integer.class).single()).isOne();
        assertThat(jdbc.sql("select batch_calls from kma_batch_quota where request_date=:date")
                .param("date", now.toLocalDate()).query(Integer.class).single()).isOne();
    }
}
