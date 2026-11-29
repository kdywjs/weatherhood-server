package com.weatherhood.today.entity;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** 지역 엔티티의 격자·대표 좌표와 공급 위치 매핑의 결측 처리를 검증한다. */
class WeatherRegionTest {
    @Test
    void mapsGridCoordinatesWithoutAssumingOptionalProviderMappings() {
        var region = new WeatherRegion("seoul-jongno", "서울 종로구", true, 60, 127, "종로구", "중구");

        assertThat(region.grid()).isEqualTo("60,127");
        assertThat(region.nx()).isEqualTo(60);
        assertThat(region.ny()).isEqualTo(127);
        assertThat(region.pm10Station()).isEqualTo("종로구");
        assertThat(region.pm25Station()).isEqualTo("중구");
        assertThat(region.midLandCode()).isNull();
        assertThat(region.midTemperatureCode()).isNull();
        assertThat(region.sunLocation()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"60,", ",127"})
    void requiresBothGridAxes(Integer nx, Integer ny) {
        var region = new WeatherRegion("unmapped", "미매핑", false, nx, ny, null, null);

        assertThat(region.grid()).isNull();
    }

    @ParameterizedTest
    @CsvSource({",127", "37,", "NaN,127", "37,Infinity", "-91,120", "91,120", "37,-181", "37,181"})
    void rejectsMissingAndInvalidSunCoordinates(Double latitude, Double longitude) {
        var region = new WeatherRegion("unmapped", "미매핑", false, null, null, null, null, latitude, longitude);

        assertThat(region.sunLocation()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"-90,-180", "0,0", "90,180", "37.57,126.98"})
    void formatsValidSunCoordinatesInLatitudeLongitudeOrder(Double latitude, Double longitude) {
        var region = new WeatherRegion("mapped", "매핑", true, null, null, null, null, latitude, longitude);

        assertThat(region.sunLocation()).isEqualTo(latitude + "," + longitude);
    }
}
