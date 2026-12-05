package com.weatherhood.today.dto;


/**
 * 현재 확인 가능한 날씨 요약.
 *
 * @param temperatureC 최근 2시간의 실황 → 현재 정시 예보 → 마지막 실황 순의 기온(섭씨), 모두 없으면 null
 * @param airQuality   최신 미세먼지 측정 요약, 모두 없으면 null; 하루 평균이나 예보가 아님
 */
public record CurrentWeather(Double temperatureC, AirQuality airQuality) {
}
