package com.weatherhood.notification;

import com.weatherhood.weekly.dto.WeeklyWeatherResponse.Day;
import com.weatherhood.weekly.dto.WeeklyWeatherResponse.Period;
import java.time.LocalDate;
import java.util.Map;

/** 잠금 화면 문구와 탭으로 열 지역·날짜를 같은 예보에서 구성한다. */
record WeatherPush(String title, String body, String regionId, String regionName, LocalDate targetDate) {
    Map<String, Object> payload() {
        return Map.of("aps", Map.of("alert", Map.of("title", title, "body", body), "sound", "default"),
                "regionId", regionId, "regionName", regionName, "targetDate", targetDate.toString());
    }

    static WeatherPush forecast(String id, String name, Day day, boolean evening) {
        String[] parts = name.strip().split("\\s+");
        String area = parts[parts.length - 1];
        String when = evening ? "내일 " : "오늘 ";
        for (boolean morning : new boolean[]{true, false}) {
            Period period = morning ? day.morning() : day.afternoon();
            if (period == null || period.precipitationType() == null) {
                continue;
            }
            String weather = switch (period.precipitationType()) {
                case "rain", "drizzle" -> "비가 온대요";
                case "shower" -> "소나기 예보가 있어요";
                case "snow", "snow_flurries" -> "눈이 온대요";
                case "rain_snow", "drizzle_snow_flurries" -> "눈비가 온대요";
                default -> null;
            };
            if (weather != null) {
                String time = morning ? "오전에 " : "오후에 ";
                return new WeatherPush(area + "엔 " + when + time + weather, "작은 우산 하나 챙겨 가요.",
                        id, name, day.date());
            }
        }
        String detail;
        if (day.temperatureMinC() != null && day.temperatureMaxC() != null) {
            detail = "최저 " + degrees(day.temperatureMinC()) + ", 최고 " + degrees(day.temperatureMaxC()) + "예요.";
        } else if (day.temperatureMaxC() != null) {
            detail = "낮 최고 기온은 " + degrees(day.temperatureMaxC()) + "예요.";
        } else if (day.temperatureMinC() != null) {
            detail = "최저 기온은 " + degrees(day.temperatureMinC()) + "예요.";
        } else {
            return null;
        }
        return new WeatherPush(area + "의 " + when + "기온을 살펴봤어요", detail, id, name, day.date());
    }

    private static String degrees(double temperature) {
        return Math.round(temperature) + "도";
    }
}
