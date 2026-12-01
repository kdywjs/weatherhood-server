package com.weatherhood.today.grid;

import com.weatherhood.today.dto.WeatherField;
import java.time.OffsetDateTime;

/** 한 번의 전국 격자 호출을 식별하는 한국 발표 시각·대상 시각·공급 요소. */
record GridChart(OffsetDateTime issued, OffsetDateTime target, Element element) {
    enum Element {
        TMP(WeatherField.TEMPERATURE), SKY(WeatherField.SKY), PTY(WeatherField.PRECIPITATION_TYPE),
        POP(WeatherField.PROBABILITY), TMN(WeatherField.MIN), TMX(WeatherField.MAX);

        final WeatherField field;

        Element(WeatherField field) {
            this.field = field;
        }
    }
}
