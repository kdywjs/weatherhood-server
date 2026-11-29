package com.weatherhood.common.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.weatherhood.common.response.ApiResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;

/** 핸들러를 직접 호출해 예외의 공개 오류 코드, 응답 상태와 헤더 매핑을 검증한다. */
@ExtendWith(OutputCaptureExtension.class)
class GlobalExceptionHandlerTest {
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @ParameterizedTest
    @CsvSource({
            "INVALID_REQUEST,400,INVALID_REQUEST",
            "REGION_NOT_FOUND,404,REGION_NOT_FOUND",
            "NOT_FOUND,404,NOT_FOUND",
            "UNSUPPORTED_REGION,422,UNSUPPORTED_REGION",
            "UNSUPPORTED_FORECAST_DATE,422,UNSUPPORTED_FORECAST_DATE",
            "LOCATION_NOT_FOUND,422,REGION001",
            "TIMELINE_UNAVAILABLE,503,TIMELINE_UNAVAILABLE",
            "WEATHER_UNAVAILABLE,503,WEATHER_UNAVAILABLE",
            "WEEKLY_WEATHER_UNAVAILABLE,503,WEEKLY_WEATHER_UNAVAILABLE",
            "AUTH_UNAVAILABLE,503,AUTH003",
            "LOCATION_UNAVAILABLE,503,REGION003",
            "REGION_MAPPING_UNAVAILABLE,503,REGION002",
            "METHOD_NOT_ALLOWED,405,METHOD_NOT_ALLOWED",
            "UNSUPPORTED_MEDIA_TYPE,415,UNSUPPORTED_MEDIA_TYPE",
            "NOT_ACCEPTABLE,406,NOT_ACCEPTABLE",
            "UNAUTHENTICATED,401,AUTH001",
            "INVALID_APPLE_CREDENTIAL,401,AUTH002",
            "SAVED_REGION_LIMIT,409,REGION004",
            "REGION_ORDER_CONFLICT,409,REGION005",
            "DEFAULT_REGION_NOT_SAVED,409,REGION006",
            "INTERNAL_ERROR,500,INTERNAL_ERROR"
    })
    void mapsBusinessErrorsToTheirPublicStatusCodeAndHeaders(ErrorCode code, int status, String publicCode) {
        var response = handler.application(new ApplicationException(code));

        assertError(response, status, publicCode);
        assertThat(response.getBody().error().retryAfterSeconds()).isNull();
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
        if (status == 401) {
            assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        } else {
            assertThat(response.getHeaders().containsHeader(HttpHeaders.WWW_AUTHENTICATE)).isFalse();
        }
    }

    @Test
    void sendsRetryDelayWhenKnownForUnavailableResponses() {
        var response = handler.application(new ApplicationException(ErrorCode.WEEKLY_WEATHER_UNAVAILABLE, 42L));

        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("42");
        assertThat(response.getBody().error().retryAfterSeconds()).isEqualTo(42L);
    }

    @Test
    void rejectsNegativeRetryDelaysAndAllowsAnImmediateRetry() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new ApplicationException(ErrorCode.WEATHER_UNAVAILABLE, -1L));

        var response = handler.application(new ApplicationException(ErrorCode.WEATHER_UNAVAILABLE, 0L));

        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("0");
    }

    @Test
    void returnsAllowedMethodsWhenHttpMethodIsUnsupported() {
        var response = handler.methodNotAllowed(
                new HttpRequestMethodNotSupportedException("PATCH", List.of("GET", "PUT")));

        assertError(response, 405, "METHOD_NOT_ALLOWED");
        assertThat(response.getHeaders().getAllow()).containsExactlyInAnyOrder(HttpMethod.GET, HttpMethod.PUT);

        var unspecified = handler.methodNotAllowed(new HttpRequestMethodNotSupportedException("PATCH"));
        assertError(unspecified, 405, "METHOD_NOT_ALLOWED");
        assertThat(unspecified.getHeaders().getAllow()).isEmpty();
    }

    @Test
    void convertsFrameworkFailuresToSafeResponses(CapturedOutput output) {
        var failure = new IllegalStateException("private provider payload",
                new IllegalArgumentException("private cause"));

        assertError(handler.invalidRequest(failure), 400, "INVALID_REQUEST");
        assertError(handler.unsupportedMedia(failure), 415, "UNSUPPORTED_MEDIA_TYPE");
        assertError(handler.notAcceptable(failure), 406, "NOT_ACCEPTABLE");
        assertError(handler.notFound(failure), 404, "NOT_FOUND");
        var unexpected = handler.unexpected(failure);
        assertError(unexpected, 500, "INTERNAL_ERROR");
        assertThat(output.getAll()).contains("java.lang.IllegalStateException")
                .doesNotContain("private provider payload", "private cause");
        assertThat(unexpected.getBody().error().message())
                .doesNotContain("private provider payload", "private cause");
    }

    private void assertError(ResponseEntity<ApiResponse<Void>> response, int status, String code) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getBody().data()).isNull();
        assertThat(response.getBody().error().code()).isEqualTo(code);
        assertThat(response.getBody().error().message()).isNotBlank();
    }
}
