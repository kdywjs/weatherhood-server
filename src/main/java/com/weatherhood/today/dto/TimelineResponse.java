package com.weatherhood.today.dto;

import java.time.LocalDate;
import java.util.Map;

/** 선택 날짜의 하루 정보와 시간별 예보.
 * @param region 행정동
 * @param date 대상 날짜
 * @param timezone 시간대
 * @param daily 하루 공통 정보
 * @param hourly 정시별 자료
 */
public record TimelineResponse(RegionResponse region, LocalDate date, String timezone, DailyWeather daily,
                               Map<String, HourlyWeather> hourly) {
}
