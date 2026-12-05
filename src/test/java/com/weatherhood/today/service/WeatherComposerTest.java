package com.weatherhood.today.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.weatherhood.today.dto.ExactPrecipitation;
import com.weatherhood.today.dto.PollutantReading;
import com.weatherhood.today.dto.SunEvent;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.entity.WeatherRegion;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** 메모리의 날씨 값으로 출처 우선순위, 유효 시간과 슬롯 조합을 검증한다. */
class WeatherComposerTest {
    private static final OffsetDateTime CURRENT_HOUR = OffsetDateTime.parse("2026-11-29T10:00:00+09:00");
    private static final OffsetDateTime NOW = CURRENT_HOUR.plusMinutes(30);
    private static final OffsetDateTime START = CURRENT_HOUR.minusHours(10);
    private static final String GRID = "60,127";
    private static final String SUN = "37.5,127.0";
    private static final WeatherRegion REGION =
            new WeatherRegion("seoul", "서울", true, 60, 127, "중구", "마포구", 37.5, 127.0);
    private final WeatherComposer composer = new WeatherComposer();

    @Test
    void usesObservationBeforeForecastAndLatestEligibleForecastForEachMissingField() {
        var rain = new ExactPrecipitation(2.5, CURRENT_HOUR.minusHours(1), CURRENT_HOUR);
        var data = List.of(
                grid(WeatherSource.OBSERVATION, WeatherField.TEMPERATURE, CURRENT_HOUR, CURRENT_HOUR, 8.0),
                grid(WeatherSource.ULTRA, WeatherField.TEMPERATURE, CURRENT_HOUR, CURRENT_HOUR.minusMinutes(30), 7.0),
                grid(WeatherSource.SHORT, WeatherField.SKY, CURRENT_HOUR, CURRENT_HOUR.minusHours(3), "cloudy"),
                grid(WeatherSource.SHORT, WeatherField.SKY, CURRENT_HOUR, CURRENT_HOUR.minusHours(1), "clear"),
                grid(WeatherSource.SHORT, WeatherField.SKY, CURRENT_HOUR, CURRENT_HOUR.plusMinutes(5), "overcast"),
                grid(WeatherSource.ULTRA, WeatherField.PRECIPITATION_AMOUNT, CURRENT_HOUR,
                        CURRENT_HOUR.minusHours(1), rain),
                grid(WeatherSource.SHORT, WeatherField.HUMIDITY, CURRENT_HOUR, CURRENT_HOUR.minusHours(13), 90.0),
                new WeatherDatum(WeatherSource.OBSERVATION, "61,128", WeatherField.WIND, CURRENT_HOUR,
                        CURRENT_HOUR, 7.5));

        var result = composer.composeTodayWeather(REGION, NOW.toLocalDate(), NOW, data);

        assertThat(result.current().temperatureC()).isEqualTo(8.0);
        assertThat(result.hourly()).hasSize(24).containsEntry("00:00", null).containsEntry("23:00", null);
        var hour = result.hourly().get("10:00");
        assertThat(hour.temperatureC()).isEqualTo(8.0);
        assertThat(hour.sky()).isEqualTo("clear");
        assertThat(hour.precipitationAmount()).isEqualTo(rain);
        assertThat(hour.humidityPercent()).isEqualTo(90);
        assertThat(hour.windSpeedMps()).isNull();
        assertThat(WeatherComposer.hasNoWeatherData(result)).isFalse();
    }

    @Test
    void fillsCurrentFromThisHoursForecastUntilAnObservationArrives() {
        var previousIssue = START.minusHours(7);
        var yesterday = grid(WeatherSource.SHORT, WeatherField.TEMPERATURE, CURRENT_HOUR, previousIssue, 0.0);
        var newMissing = grid(WeatherSource.SHORT, WeatherField.TEMPERATURE, CURRENT_HOUR, START.plusHours(8), null);
        var otherHour = grid(WeatherSource.SHORT, WeatherField.TEMPERATURE, CURRENT_HOUR.plusHours(1),
                START.plusHours(8), 9.0);
        var ultra = grid(WeatherSource.ULTRA, WeatherField.TEMPERATURE, CURRENT_HOUR, CURRENT_HOUR.minusHours(1), 1.0);
        var observed = grid(WeatherSource.OBSERVATION, WeatherField.TEMPERATURE, CURRENT_HOUR.minusHours(1),
                CURRENT_HOUR.minusHours(1), 2.0);
        var cached = composer.composeTodayWeather(REGION, NOW.toLocalDate(), NOW, List.of(yesterday, newMissing,
                otherHour));
        assertThat(cached.current().temperatureC()).isZero();
        assertThat(cached.hourly().get("10:00").temperatureC()).isZero();
        assertThat(composer.composeTodayWeather(REGION, NOW.toLocalDate(), NOW, List.of(yesterday, ultra))
                .current().temperatureC()).isEqualTo(1.0);
        assertThat(composer.composeTodayWeather(REGION, NOW.toLocalDate(), NOW, List.of(yesterday, ultra, observed))
                .current().temperatureC()).isEqualTo(2.0);
    }

    @Test
    void keepsStationReadingsSeparateAndDoesNotCopyThemIntoForecastHours() {
        var pm10 = new PollutantReading(18.0, "good", CURRENT_HOUR.minusHours(1), CURRENT_HOUR);
        var pm25 = new PollutantReading(6.0, "good", CURRENT_HOUR.minusHours(1), CURRENT_HOUR);
        var oldHour = CURRENT_HOUR.minusHours(3);
        var data = List.of(
                new WeatherDatum(WeatherSource.AIR, "중구", WeatherField.PM10, CURRENT_HOUR, CURRENT_HOUR, pm10),
                new WeatherDatum(WeatherSource.AIR, "중구", WeatherField.PM25, CURRENT_HOUR, CURRENT_HOUR, pm10),
                new WeatherDatum(WeatherSource.AIR, "마포구", WeatherField.PM25, CURRENT_HOUR, CURRENT_HOUR, pm25),
                grid(WeatherSource.OBSERVATION, WeatherField.TEMPERATURE, oldHour, oldHour, 4.0),
                grid(WeatherSource.OBSERVATION, WeatherField.TEMPERATURE, NOW.plusMinutes(5), NOW, 15.0),
                grid(WeatherSource.SHORT, WeatherField.TEMPERATURE, CURRENT_HOUR.plusHours(1), CURRENT_HOUR, 11.0));

        var result = composer.composeTodayWeather(REGION, NOW.toLocalDate(), NOW, data);

        assertThat(result.current().temperatureC()).isEqualTo(4.0);
        assertThat(result.current().airQuality().pm10()).isEqualTo(pm10);
        assertThat(result.current().airQuality().pm25()).isEqualTo(pm25);
        assertThat(result.hourly().get("10:00").airQuality()).isEqualTo(result.current().airQuality());
        assertThat(result.hourly().get("07:00").temperatureC()).isEqualTo(4.0);
        assertThat(result.hourly().get("11:00").airQuality()).isNull();
    }

    @Test
    void picksRecentDailyExtremesAndSunEventsOnTheRequestedKoreanDate() {
        var sunrise = START.plusHours(7);
        var sunset = START.plusHours(17);
        var data = List.of(
                grid(WeatherSource.SHORT, WeatherField.MIN, START.plusHours(6), START.minusHours(2), -5.0),
                grid(WeatherSource.SHORT, WeatherField.MIN, START.plusHours(6), START.minusHours(1), 2.0),
                grid(WeatherSource.SHORT, WeatherField.MIN, START.plusHours(6), START.plusHours(2), 4.0),
                grid(WeatherSource.SHORT, WeatherField.MIN, START.plusHours(6), START.plusHours(5), null),
                grid(WeatherSource.SHORT, WeatherField.MIN, START.plusHours(6), NOW.plusHours(1), 12.0),
                grid(WeatherSource.ULTRA, WeatherField.MAX, START.plusHours(15), START.plusHours(2), 90.0),
                grid(WeatherSource.SHORT, WeatherField.MAX, START.plusHours(15), START.plusHours(2), 13.0),
                new WeatherDatum(WeatherSource.SUN, SUN, WeatherField.SUNRISE, START.minusDays(1), START,
                        new SunEvent(sunrise.minusDays(1), "서울", 37.5, 127.0)),
                sun(WeatherField.SUNRISE, SUN, START.plusHours(3), sunrise.minusDays(1)),
                sun(WeatherField.SUNRISE, SUN, START.plusHours(2), null),
                sun(WeatherField.SUNRISE, SUN, START.plusHours(1), sunrise.withOffsetSameInstant(ZoneOffset.UTC)),
                sun(WeatherField.SUNSET, "35.0,129.0", START.plusHours(2), sunset.plusMinutes(40)),
                sun(WeatherField.SUNSET, SUN, START.plusHours(1), sunset));

        var result = composer.composeTodayWeather(REGION, NOW.toLocalDate(), NOW, data);

        assertThat(result.daily().temperatureMinC()).isEqualTo(4.0);
        assertThat(result.daily().temperatureMaxC()).isEqualTo(13.0);
        assertThat(result.daily().sunriseAt()).isEqualTo(sunrise);
        assertThat(result.daily().sunsetAt()).isEqualTo(sunset);
        assertThat(result.hourly().values()).containsOnlyNulls();
    }

    @Test
    void futureDailyExtremesRetainLatestForecastForEachField() {
        var date = NOW.toLocalDate().plusDays(1);
        var target = START.plusDays(1).plusHours(6);
        var data = List.of(
                grid(WeatherSource.SHORT, WeatherField.MIN, target, NOW.minusHours(13), -1.0),
                grid(WeatherSource.SHORT, WeatherField.MIN, target, NOW.minusHours(12), 2.0),
                grid(WeatherSource.SHORT, WeatherField.MAX, target, NOW.minusHours(13), 13.0),
                grid(WeatherSource.SHORT, WeatherField.TEMPERATURE, target, NOW.minusHours(1), 12.0));

        var result = composer.composeTodayWeather(REGION, date, NOW, data);

        assertThat(result.daily().temperatureMinC()).isEqualTo(2.0);
        assertThat(result.daily().temperatureMaxC()).isEqualTo(13);
        assertThat(result.hourly().get("06:00").temperatureC()).isEqualTo(12.0);
    }

    @ParameterizedTest
    @MethodSource("usabilityCases")
    void appliesPublicationTargetAndSourceSpecificFreshnessRules(
            WeatherSource source, OffsetDateTime target, OffsetDateTime issued, Object value, boolean usable) {
        assertThat(composer.isUsable(grid(source, WeatherField.TEMPERATURE, target, issued, value), NOW))
                .isEqualTo(usable);
    }

    private static Stream<Arguments> usabilityCases() {
        return Stream.of(
                Arguments.of(WeatherSource.SHORT, CURRENT_HOUR, CURRENT_HOUR, null, false),
                Arguments.of(WeatherSource.OBSERVATION, CURRENT_HOUR, NOW.plusMinutes(1), 8.0, false),
                Arguments.of(WeatherSource.OBSERVATION, NOW.plusMinutes(1), NOW, 8.0, false),
                Arguments.of(WeatherSource.AIR, NOW, NOW, 8.0, true),
                Arguments.of(WeatherSource.SUN, NOW, START, 8.0, true),
                Arguments.of(WeatherSource.SUN, NOW.plusDays(1), START, 8.0, false),
                Arguments.of(WeatherSource.MID_LAND, NOW, START, 8.0, false),
                Arguments.of(WeatherSource.MID_TEMP, NOW, START, 8.0, false),
                Arguments.of(WeatherSource.SHORT, CURRENT_HOUR, CURRENT_HOUR.plusMinutes(1), 8.0, false),
                Arguments.of(WeatherSource.SHORT, CURRENT_HOUR, CURRENT_HOUR.minusHours(12), 8.0, true),
                Arguments.of(WeatherSource.ULTRA, CURRENT_HOUR, CURRENT_HOUR.minusHours(6).minusMinutes(1), 8.0, true),
                Arguments.of(WeatherSource.ULTRA, NOW.plusHours(1), NOW.minusHours(6), 8.0, true));
    }

    private static WeatherDatum grid(WeatherSource source, WeatherField field, OffsetDateTime target,
                                     OffsetDateTime issued, Object value) {
        return new WeatherDatum(source, GRID, field, target, issued, value);
    }

    private static WeatherDatum sun(WeatherField field, String location, OffsetDateTime issued, OffsetDateTime time) {
        return new WeatherDatum(WeatherSource.SUN, location, field, START, issued,
                new SunEvent(time, "서울", 37.5, 127.0));
    }
}
