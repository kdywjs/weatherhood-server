package com.weatherhood.weekly.batch;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.service.WeatherCollector;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class MidRangeBatchTest {
    @Test
    void pollsCurrentReleaseAndSurvivesStoreFailure() {
        var now = OffsetDateTime.parse("2026-12-01T14:00:00+09:00");
        var clock = Clock.fixed(Instant.from(now), ZoneOffset.UTC);
        var store = mock(MidRangeStore.class);
        var collector = mock(WeatherCollector.class);
        var request = new Request(WeatherSource.MID_TEMP, "site", now.minusDays(1).withHour(18).withMinute(0));
        when(store.findNext(request.release(), now)).thenReturn(Optional.of(request));
        var batch = new MidRangeBatch(store, collector, clock);
        batch.poll();
        verify(collector).collectMidRangeBatch(request, now);
        doThrow(new IllegalStateException()).when(store).findNext(any(), any());
        batch.poll();
        batch.start();
        batch.stop();
    }
}
