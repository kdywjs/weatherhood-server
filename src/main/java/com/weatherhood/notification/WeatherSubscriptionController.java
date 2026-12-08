package com.weatherhood.notification;

import com.weatherhood.auth.service.SecretTokens;
import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import com.weatherhood.common.response.ApiResponse;
import com.weatherhood.today.repository.WeatherRegionRepository;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 기기 안에서 만든 비밀 식별자를 가진 설치만 자신의 수신 설정을 교체·해지한다. */
@RestController
class WeatherSubscriptionController {
    private final JdbcClient db;
    private final WeatherRegionRepository regions;

    WeatherSubscriptionController(JdbcClient db, WeatherRegionRepository regions) {
        this.db = db;
        this.regions = regions;
    }

    @PutMapping("/api/v1/notifications/subscription")
    ApiResponse<Map<String, Boolean>> saveSubscription(
            @RequestHeader(name = "X-Installation-Key", defaultValue = "") String key,
            @Valid @RequestBody PushRegistrationRequest request) {
        String installation = installationHash(key);
        var region = regions.findById(request.regionId())
                .orElseThrow(() -> new ApplicationException(ErrorCode.REGION_NOT_FOUND));
        if (!region.supported() || region.grid() == null) {
            throw new ApplicationException(ErrorCode.UNSUPPORTED_REGION);
        }
        if (request.morning() == null && request.evening() == null) {
            throw new ApplicationException(ErrorCode.INVALID_REQUEST);
        }
        db.sql("""
                insert into weather_subscription as s (installation, device_token, environment, region_id, morning, evening)
                values (?, ?, ?, ?, cast(? as time), cast(? as time))
                on conflict (installation) do update set device_token = excluded.device_token,
                    environment = excluded.environment, region_id = excluded.region_id, morning = excluded.morning,
                    evening = excluded.evening, changed_at = now()
                where (s.device_token,s.environment,s.region_id,s.morning,s.evening) is distinct from
                    (excluded.device_token,excluded.environment,excluded.region_id,excluded.morning,excluded.evening)
                """).params(installation, request.deviceToken(), request.environment(), request.regionId(),
                        request.morning(), request.evening()).update();
        return ApiResponse.success(Map.of("saved", true));
    }

    @DeleteMapping("/api/v1/notifications/subscription")
    ApiResponse<Map<String, Boolean>> deleteSubscription(
            @RequestHeader(name = "X-Installation-Key", defaultValue = "") String key) {
        db.sql("delete from weather_subscription where installation = ?").param(installationHash(key)).update();
        return ApiResponse.success(Map.of("saved", true));
    }

    private static String installationHash(String key) {
        if (!key.matches("[0-9a-f]{64}")) {
            throw new ApplicationException(ErrorCode.INVALID_REQUEST);
        }
        return SecretTokens.hashToken(key);
    }
}
