package com.weatherhood.today.client;

import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.client.WeatherProvider.Result;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherField;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.exception.WeatherProviderException;
import com.weatherhood.today.exception.WeatherProviderException.Reason;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** 기상청 중기 조회서비스의 일 기온과 실제 반일 예보만 정규화한다. */
final class KmaMidRangeNormalizer {
    private KmaMidRangeNormalizer() {
    }

    static Result normalizeForecast(Request request, JsonNode body, JsonNode items) {
        if (items.isEmpty() && body.path("totalCount").asInt(-1) == 0) {
            return new Result(List.of(), false);
        }
        if (items.size() != 1 || body.path("totalCount").asInt(-1) != 1
                || !request.location().equals(items.get(0).path("regId").asString(""))) {
            throw new WeatherProviderException(Reason.INVALID_RESPONSE, false, 300);
        }
        JsonNode item = items.get(0);
        var values = new ArrayList<WeatherDatum>();
        boolean complete = true;
        // 18시 발표의 기온은 D+5~10, 육상 반일은 D+5~7. D+8~10 육상은 하루 요약이다.
        for (int day = 5; day <= (request.source() == WeatherSource.MID_LAND ? 7 : 10); day++) {
            OffsetDateTime date = request.release().plusDays(day).withHour(0);
            int before = values.size();
            if (request.source() == WeatherSource.MID_LAND) {
                boolean morning = addHalfDay(request, values, date, item.path("wf" + day + "Am").asString(""));
                boolean afternoon = addHalfDay(request, values, date.withHour(12),
                        item.path("wf" + day + "Pm").asString(""));
                complete &= morning && afternoon;
            } else {
                addValue(request, values, date, WeatherField.MIN, parseTemperature(item.path("taMin" + day)));
                addValue(request, values, date, WeatherField.MAX, parseTemperature(item.path("taMax" + day)));
                complete &= values.size() - before == 2;
            }
        }
        return new Result(List.copyOf(values), complete);
    }

    private static Double parseTemperature(JsonNode node) {
        var value = node.asString("");
        // 공식 계약의 정수 섭씨 값만 사용한다. 오류 센티널이나 누락은 저장하지 않는다.
        return value.matches("-?[0-9]{1,2}") ? Double.valueOf(value) : null;
    }

    private static boolean addHalfDay(Request request, List<WeatherDatum> values, OffsetDateTime target, String raw) {
        String weather = raw.replaceAll("\\s+", "");
        String skyCode = switch (weather) {
            case "맑음" -> "WB01";
            case "구름조금" -> "WB02";
            case "구름많음", "구름많고비", "구름많고눈", "구름많고비/눈", "구름많고눈/비", "구름많고소나기" -> "WB03";
            case "흐림", "흐리고비", "흐리고눈", "흐리고비/눈", "흐리고눈/비", "흐리고소나기" -> "WB04";
            default -> null;
        };
        if (skyCode == null) {
            return false;
        }
        String precipitationCode = switch (weather) {
            case "구름많고비", "흐리고비" -> "WB09";
            case "구름많고소나기", "흐리고소나기" -> "WB10";
            case "구름많고비/눈", "흐리고비/눈" -> "WB11";
            case "구름많고눈", "흐리고눈" -> "WB12";
            case "구름많고눈/비", "흐리고눈/비" -> "WB13";
            default -> null;
        };
        addValue(request, values, target, WeatherField.SKY, skyCode);
        addValue(request, values, target, WeatherField.PRECIPITATION_TYPE, precipitationCode);
        return true;
    }

    private static void addValue(Request request, List<WeatherDatum> values, OffsetDateTime target,
                                 WeatherField field, Object value) {
        if (value != null) {
            values.add(new WeatherDatum(request.source(), request.location(), field, target, request.release(), value));
        }
    }
}
