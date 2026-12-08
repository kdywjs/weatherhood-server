package com.weatherhood.notification;

import static com.weatherhood.today.service.WeatherSchedule.KST;

import com.weatherhood.auth.dto.SessionIdentity;
import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import com.weatherhood.common.response.ApiResponse;
import com.weatherhood.today.repository.WeatherRegionRepository;
import jakarta.validation.Valid;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** dev에서 인증된 사용자가 자기 iPhone의 토큰으로 고정된 테스트 문구를 요청한다. */
@RestController
@Profile("dev")
class PushTestController {
    private final ApplePushClient apple;
    private final JdbcClient db;
    private final WeatherRegionRepository regions;
    private final Clock clock;

    PushTestController(ApplePushClient apple, JdbcClient db, WeatherRegionRepository regions, Clock clock) {
        this.apple = apple;
        this.db = db;
        this.regions = regions;
        this.clock = clock;
    }

    @PostMapping("/api/v1/me/notifications/test")
    ResponseEntity<?> sendTestNotification(@AuthenticationPrincipal SessionIdentity identity,
                                           @Valid @RequestBody PushRegistrationRequest request) {
        var region = regions.findById(request.regionId())
                .orElseThrow(() -> new ApplicationException(ErrorCode.REGION_NOT_FOUND));
        if (!apple.available()) {
            return ResponseEntity.status(503).body(ApiResponse.failure("PUSH_UNAVAILABLE", "알림 발송 준비 중이에요.", null));
        }
        int claimed = db.sql("""
                insert into weather_push_test as t (user_id, requested_at) values (?, now())
                on conflict (user_id) do update set requested_at = now()
                where t.requested_at <= now() - interval '1 minute'
                """).param(identity.userId()).update();
        if (claimed == 0) {
            return ResponseEntity.status(429).body(ApiResponse.failure("PUSH_WAIT", "1분 뒤 다시 시도해 주세요.", 60L));
        }
        var push = new WeatherPush("웨더후드에서 인사하러 왔어요!", "테스트 알림이에요. 누르면 동네 날씨를 열어요.",
                region.id(), region.name(), LocalDate.now(clock.withZone(KST)));
        var result = apple.send(request.deviceToken(), request.environment(), push,
                clock.instant().plus(Duration.ofMinutes(5)), "weatherhood-test");
        if (result == ApplePushClient.Outcome.ACCEPTED) {
            return ResponseEntity.ok(ApiResponse.success(java.util.Map.of("accepted", true)));
        }
        return ResponseEntity.status(502).body(ApiResponse.failure("PUSH_FAILED", "Apple 푸시 접수를 확인하지 못했어요.", null));
    }
}
