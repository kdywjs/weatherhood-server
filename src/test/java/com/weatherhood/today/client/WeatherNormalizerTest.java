package com.weatherhood.today.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.weatherhood.today.dto.ExactPrecipitation;
import com.weatherhood.today.dto.PollutantReading;
import com.weatherhood.today.dto.Precipitation;
import com.weatherhood.today.dto.PrecipitationRange;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class WeatherNormalizerTest {
    private final OffsetDateTime end = OffsetDateTime.parse("2026-11-15T00:00:00+09:00");
    private final JsonMapper mapper = JsonMapper.builder().build();

    @ParameterizedTest
    @CsvSource({"0,false", "0.2,true", "100,true", "0.1,", "101,", "-999,", "NaN,", "null,"})
    void readsLightningOnlyFromValidUltraForecasts(String raw, Boolean expected) {
        var items = mapper.readTree("""
                [{"baseDate":"20261205","baseTime":"1430","fcstDate":"20261205","fcstTime":"1500",
                  "category":"LGT","fcstValue":"%s"}]
                """.formatted(raw));
        var values = WeatherNormalizer.normalizeKmaItems(WeatherSource.ULTRA, "60,127", items);
        if (expected == null) {
            assertThat(values).isEmpty();
        } else {
            assertThat(values).extracting(WeatherDatum::value).containsExactly(expected);
        }
        assertThat(WeatherNormalizer.normalizeKmaItems(WeatherSource.SHORT, "60,127", items)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"0,none", "1,rain", "2,rain_snow", "3,snow", "4,shower", "5,drizzle",
            "6,drizzle_snow_flurries", "7,snow_flurries"})
    void precipitationTypesPreserveMeaningAndRespectSource(int code, String expected) {
        for (WeatherSource source : List.of(WeatherSource.OBSERVATION, WeatherSource.ULTRA, WeatherSource.SHORT)) {
            var items = mapper.readTree("""
                    [{"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0000",
                      "category":"PTY","obsrValue":"%s","fcstValue":"%s"}]
                    """.formatted(code, code));
            var values = WeatherNormalizer.normalizeKmaItems(source, "60,127", items);
            if (source == WeatherSource.SHORT && code > 4) {
                assertThat(values).isEmpty();
            } else {
                assertThat(values).extracting(WeatherDatum::value).containsExactly(expected);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"900", "999", "-900", "-999", "NaN", "Infinity", "", "null", "1..0mm",
            "900mm이상", "-1mm미만", "1mmmm"})
    void missingAndMalformedPrecipitationNeverBecomesAValue(String raw) {
        for (WeatherSource source : List.of(WeatherSource.OBSERVATION, WeatherSource.ULTRA, WeatherSource.SHORT)) {
            assertThat(WeatherNormalizer.parsePrecipitation(source, raw, end.minusHours(1), end)).isNull();
        }
    }

    @Test
    void forecastNoRainDoesNotTurnMissingObservationIntoZero() {
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.SHORT, "-", end.minusHours(1), end))
                .isEqualTo(new ExactPrecipitation(0, end.minusHours(1), end));
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.OBSERVATION, "-", end.minusHours(1), end))
                .isNull();
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.SHORT, null, end.minusHours(1), end)).isNull();
    }

    @Test
    void numericForecastCategoriesAreDifferentFromMeasuredAmounts() {
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.OBSERVATION, "35", end.minusHours(1), end))
                .isEqualTo(new ExactPrecipitation(35, end.minusHours(1), end));
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.SHORT, "35", end.minusHours(1), end))
                .isEqualTo(new PrecipitationRange(30, 50.0, true, false, end.minusHours(1), end));
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.ULTRA, "50", end.minusHours(1), end))
                .isEqualTo(new PrecipitationRange(50, null, true, false, end.minusHours(1), end));
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.SHORT, "0.2", end.minusHours(1), end))
                .isEqualTo(new ExactPrecipitation(0.2, end.minusHours(1), end));
    }

    @Test
    void missingJsonValuesPreserveValidSiblingsAndMidnightPeriod() {
        var items = mapper.readTree("""
                [
                  {"baseDate":"20261114","baseTime":"2300","fcstDate":"20261114","fcstTime":"2400",
                   "category":"PCP","fcstValue":"0"},
                  {"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0100",
                   "category":"PCP","fcstValue":null},
                  {"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0200",
                   "category":"PCP"},
                  {"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0000",
                   "category":"PTY","fcstValue":"8"},
                  {"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0000",
                   "category":"TMP","fcstValue":"-1"}
                ]
                """);
        var values = WeatherNormalizer.normalizeKmaItems(WeatherSource.SHORT, "60,127", items);
        assertThat(values).hasSize(2);
        assertThat(values.getFirst().target()).isEqualTo(end);
        Precipitation amount = (Precipitation) values.getFirst().value();
        assertThat(amount).isEqualTo(new ExactPrecipitation(0, end.minusHours(1), end));
        assertThat(values.getLast().value()).isEqualTo(-1.0);
    }

    @Test
    void observationCannotInventSkyOrProbabilityButUltraForecastIncludesProbability() {
        var items = mapper.readTree("""
                [{"baseDate":"20261115","baseTime":"0000","fcstDate":"20261115","fcstTime":"0100",
                  "category":"POP","obsrValue":"60","fcstValue":"60"},
                 {"baseDate":"20261115","baseTime":"0000","fcstDate":"20261115","fcstTime":"0100",
                  "category":"SKY","obsrValue":"4","fcstValue":"4"}]
                """);
        assertThat(WeatherNormalizer.normalizeKmaItems(WeatherSource.OBSERVATION, "60,127", items)).isEmpty();
        assertThat(WeatherNormalizer.normalizeKmaItems(WeatherSource.ULTRA, "60,127", items))
                .extracting(WeatherDatum::field).containsExactly(WeatherField.PROBABILITY, WeatherField.SKY);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "NaN", "Infinity", "-1", "101", "invalid"})
    void rejectsNonFiniteMalformedAndOutOfRangeNumbers(String raw) {
        assertThat(WeatherNormalizer.parseNumberInRange(raw, 0, 100)).isNull();
    }

    @ParameterizedTest
    @CsvSource({"0,0.0", "100,100.0"})
    void numericBoundsAreInclusive(String raw, double expected) {
        assertThat(WeatherNormalizer.parseNumberInRange(raw, 0, 100)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"1 mm 미만,0,1", "1.0mm미만,0,1", "1~29mm,1,30", "1.0~29.0mm,1,30",
            "30~50mm,30,50", "30.0~50.0mm,30,50", "50mm이상,50,", "50.0mm이상,50,"})
    void convertsForecastPrecipitationLabelsToIntervals(String label, double lowerBound, Double upperBound) {
        var start = end.minusHours(1);

        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.SHORT, label, start, end))
                .isEqualTo(new PrecipitationRange(lowerBound, upperBound, true, false, start, end));
    }

    @Test
    void rejectsInvalidIntervalsAndNonPrecipitationSources() {
        var start = end.minusHours(1);

        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.SHORT, "2", null, end)).isNull();
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.SHORT, "2", start, null)).isNull();
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.SHORT, "2", end, start)).isNull();
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.SHORT, "2", start, start)).isNull();
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.AIR, "2", start, end)).isNull();
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.SUN, "2", start, end)).isNull();
        assertThat(WeatherNormalizer.parsePrecipitation(WeatherSource.SHORT, "강수 없음", start, end))
                .isEqualTo(new ExactPrecipitation(0, start, end));
    }

    @ParameterizedTest
    @CsvSource({"WSD,0,WIND,0.0", "WSD,150,WIND,150.0", "REH,100,HUMIDITY,100.0", "POP,0,PROBABILITY,0.0",
            "TMN,-12,MIN,-12.0", "TMX,41,MAX,41.0"})
    void mapsForecastNumericCategoriesToTypedFields(String category, String raw, WeatherField field, double value) {
        var items = mapper.readTree("""
                [{"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0000",
                  "category":"%s","fcstValue":"%s"}]
                """.formatted(category, raw));

        assertThat(WeatherNormalizer.normalizeKmaItems(WeatherSource.SHORT, "60,127", items))
                .containsExactly(new WeatherDatum(WeatherSource.SHORT, "60,127", field, end, end.minusHours(1), value));
    }

    @ParameterizedTest
    @CsvSource({"1,clear", "3,partly_cloudy", "4,cloudy", "2,"})
    void preservesOnlySupportedSkyCodes(String raw, String expected) {
        var items = mapper.readTree("""
                [{"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0000",
                  "category":"SKY","fcstValue":"%s"}]
                """.formatted(raw));

        var values = WeatherNormalizer.normalizeKmaItems(WeatherSource.SHORT, "60,127", items);

        if (expected == null) {
            assertThat(values).isEmpty();
        } else {
            assertThat(values).extracting(WeatherDatum::value).containsExactly(expected);
        }
    }

    @Test
    void malformedForecastDateDoesNotDiscardValidSiblingAndNonKmaSourcesCannotUseKmaItems() {
        var items = mapper.readTree("""
                [{"baseDate":"20261114","baseTime":"2300","fcstDate":"20260230","fcstTime":"0000",
                  "category":"TMP","fcstValue":"-4"},
                 {"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0000",
                  "category":"TMP","fcstValue":" 1 "},
                 {"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0000",
                  "category":"WSD","fcstValue":"151"},
                 {"baseDate":"20261114","baseTime":"2300","fcstDate":"20261115","fcstTime":"0000",
                  "category":"TMP","fcstValue":" "}]
                """);

        assertThat(WeatherNormalizer.normalizeKmaItems(WeatherSource.SHORT, "60,127", items))
                .extracting(WeatherDatum::value).containsExactly(1.0);
        assertThat(WeatherNormalizer.normalizeKmaItems(WeatherSource.AIR, "60,127", items)).isEmpty();
    }

    @Test
    void airQualityRetainsValidConcentrationAndHourlyGradeIndependently() {
        var items = mapper.readTree("""
                [{"dataTime":"2026-11-14 24:00","pm10Value":"0","pm10Grade":"4",
                  "pm25Value":"-1","pm25Grade1h":"4"},
                 {"dataTime":"2026-11-15 01:00","pm10Value":"5","pm10Grade1h":"2",
                  "pm25Value":"17","pm25Grade1h":"3"}]
                """);

        var readings = WeatherNormalizer.normalizeAirQualityItems("종로구", items);
        var nextHour = end.plusHours(1);

        assertThat(readings).containsExactly(
                new WeatherDatum(WeatherSource.AIR, "종로구", WeatherField.PM10, end, end,
                        new PollutantReading(0.0, null, end.minusHours(1), end)),
                new WeatherDatum(WeatherSource.AIR, "종로구", WeatherField.PM25, end, end,
                        new PollutantReading(null, "very_bad", end.minusHours(1), end)),
                new WeatherDatum(WeatherSource.AIR, "종로구", WeatherField.PM10, nextHour, nextHour,
                        new PollutantReading(5.0, "moderate", end, nextHour)),
                new WeatherDatum(WeatherSource.AIR, "종로구", WeatherField.PM25, nextHour, nextHour,
                        new PollutantReading(17.0, "bad", end, nextHour)));
    }

    @Test
    void airQualitySkipsFlaggedAndMalformedReadingsWithoutDiscardingValidSibling() {
        var items = mapper.readTree("""
                [{"dataTime":"bad","pm10Value":"21","pm10Grade1h":"1"},
                 {"dataTime":"2026-02-30 00:00","pm10Value":"21","pm10Grade1h":"1"},
                 {"dataTime":"2026-11-15 00:00","pm10Value":"999","pm10Grade1h":"1","pm10Flag":"점검",
                  "pm25Value":"21","pm25Grade1h":"1"},
                 {"dataTime":"2026-11-15 01:00","pm25Value":"100001","pm25Grade1h":"5"}]
                """);

        assertThat(WeatherNormalizer.normalizeAirQualityItems("종로구", items))
                .containsExactly(new WeatherDatum(WeatherSource.AIR, "종로구", WeatherField.PM25, end, end,
                        new PollutantReading(21.0, "good", end.minusHours(1), end)));
    }
}
