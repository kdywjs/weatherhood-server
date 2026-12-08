package com.weatherhood.notification;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/** APNs 토큰은 가변 길이 바이트를 16진수로 표현한다. 디버그와 배포 기기의 APNs 호스트를 구분한다. */
record PushRegistrationRequest(
        @NotBlank @Pattern(regexp = "(?:[0-9a-f]{2}){16,128}") String deviceToken,
        @NotBlank @Pattern(regexp = "development|production") String environment,
        @NotBlank @jakarta.validation.constraints.Size(max = 128) String regionId,
        @Pattern(regexp = "(?:[01][0-9]|2[0-3]):[0-5][0-9]") String morning,
        @Pattern(regexp = "(?:[01][0-9]|2[0-3]):[0-5][0-9]") String evening) {
}
