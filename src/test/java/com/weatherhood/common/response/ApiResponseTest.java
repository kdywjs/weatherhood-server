package com.weatherhood.common.response;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** 공통 응답 객체의 성공·오류 제약과 JSON 구조를 검증한다. */
class ApiResponseTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void serializesBothEnvelopeFieldsForSuccessAndFailure() {
        var success = mapper.valueToTree(ApiResponse.success("payload"));
        assertThat(success.get("data").asString()).isEqualTo("payload");
        assertThat(success.get("error").isNull()).isTrue();

        var failure = mapper.valueToTree(ApiResponse.failure("PUBLIC_ERROR", "공개 오류", null));
        assertThat(failure.get("data").isNull()).isTrue();
        var error = failure.get("error");
        assertThat(error.get("code").asString()).isEqualTo("PUBLIC_ERROR");
        assertThat(error.get("message").asString()).isEqualTo("공개 오류");
        assertThat(error.get("retryAfterSeconds").isNull()).isTrue();
    }

    @Test
    void requiresExactlyOneOfDataAndError() {
        var error = new ApiResponse.ApiError("PUBLIC_ERROR", "공개 오류", null);

        assertThatNullPointerException().isThrownBy(() -> ApiResponse.success(null));
        assertThatIllegalArgumentException().isThrownBy(() -> new ApiResponse<>(null, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new ApiResponse<>("payload", error));
    }
}
