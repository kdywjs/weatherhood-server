package com.weatherhood.weekly.service;

import static com.weatherhood.today.service.WeatherSchedule.KST;
import static com.weatherhood.weekly.service.WeeklyForecastAssembler.FORECAST_DAYS;

import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import com.weatherhood.today.dto.RegionResponse;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.entity.WeatherRegion;
import com.weatherhood.today.repository.WeatherRegionRepository;
import com.weatherhood.today.repository.WeatherStore;
import com.weatherhood.today.service.WeatherCollector;
import com.weatherhood.today.service.WeatherComposer;
import com.weatherhood.weekly.dto.WeeklyWeatherResponse;
import com.weatherhood.weekly.dto.WeeklyWeatherResponse.Day;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import org.springframework.stereotype.Service;

/** 행정동의 단기와 중기예보를 날짜별 목록으로 조합한다. */
@Service
public class WeeklyWeatherService {
    private final WeatherComposer composer = new WeatherComposer();
    private final WeatherRegionRepository regions;
    private final WeatherCollector collector;
    private final WeatherStore store;
    private final Clock clock;

    /**
     * 주간 목록을 조회하는 서비스를 구성한다.
     *
     * @param regions 행정동 저장소
     * @param collector 발표별 수집기
     * @param store 날씨 저장소
     * @param clock 조회 날짜 기준 시계
     */
    public WeeklyWeatherService(WeatherRegionRepository regions, WeatherCollector collector, WeatherStore store,
                                Clock clock) {
        this.regions = regions;
        this.collector = collector;
        this.store = store;
        this.clock = clock;
    }

    /**
     * 지역의 예보 대상일을 조회한다.
     *
     * @param regionId 행정동 ID
     * @return 한국 날짜 기준 오늘부터 일주일 안의 실제 예보
     */
    public WeeklyWeatherResponse findWeeklyWeather(String regionId) {
        var region = regions.findById(regionId).orElseThrow(() -> new ApplicationException(ErrorCode.REGION_NOT_FOUND));
        if (!region.supported() || region.grid() == null) {
            throw new ApplicationException(ErrorCode.UNSUPPORTED_REGION);
        }
        var now = OffsetDateTime.ofInstant(clock.instant(), KST);
        var start = now.toLocalDate().atStartOfDay(KST).toOffsetDateTime();

        var days = findStoredDays(region, start, now);
        if (days.isEmpty()) {
            collector.refreshWeeklyForecast(region.grid(), region.midLandCode(), region.midTemperatureCode(),
                    now, true);
            days = findStoredDays(region, start, now);
        } else {
            String refreshKey = "weekly:" + region.grid() + ":" + region.midLandCode() + ":"
                    + region.midTemperatureCode() + ":" + start;
            collector.refreshInBackground(refreshKey, () ->
                    collector.refreshWeeklyForecast(region.grid(), region.midLandCode(), region.midTemperatureCode(),
                            now, false));
        }
        if (days.isEmpty()) {
            var locations = new HashSet<String>();
            locations.add(region.grid());
            if (region.midLandCode() != null) {
                locations.add(region.midLandCode());
            }
            if (region.midTemperatureCode() != null) {
                locations.add(region.midTemperatureCode());
            }
            throw new ApplicationException(ErrorCode.WEEKLY_WEATHER_UNAVAILABLE,
                    collector.retryAfterSeconds(locations));
        }
        return new WeeklyWeatherResponse(new RegionResponse(region.id(), region.name()), KST.getId(), days);
    }

    private List<Day> findStoredDays(WeatherRegion region, OffsetDateTime start, OffsetDateTime now) {
        var end = start.plusDays(FORECAST_DAYS);
        var shortForecast = usableForecast(store.findWeeklyForecast(region.grid(), start, end), now);
        var midForecast = store.findMidRangeForecast(region.midLandCode(), region.midTemperatureCode(),
                start, end, now);
        return WeeklyForecastAssembler.composeWeeklyDays(start.toLocalDate(), shortForecast,
                WeeklyForecastAssembler.composeMidRangeDays(midForecast));
    }

    private List<WeatherDatum> usableForecast(List<WeatherDatum> data, OffsetDateTime now) {
        return data.stream().filter(value -> !value.issued().isAfter(now)).filter(value -> {
            if (value.field() == WeatherField.MIN || value.field() == WeatherField.MAX) {
                var oldest = value.target().toLocalDate().equals(now.toLocalDate())
                        ? now.toLocalDate().atStartOfDay(KST).minusHours(1).toOffsetDateTime() : now.minusHours(12);
                return !value.issued().isBefore(oldest);
            }
            return composer.isUsable(value, now);
        }).toList();
    }
}
