package com.weatherhood.region.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

/** HTTP 대역으로 카카오 좌표 조회의 요청 인코딩과 행정동·오류 변환을 검증한다. */
class KakaoRegionClientTest {
    private static final String BASE_URL = "https://kakao.example";
    private final HttpClient http = mock(HttpClient.class);
    private final HttpResponse<String> response = mock();
    private KakaoRegionClient client;

    @BeforeEach
    void configureClient() {
        client = createClient("test-key");
    }

    @Test
    void sendsWgs84CoordinatesAndSelectsAdministrativeCodeOverLegalCode() throws Exception {
        stubResponse(200, """
                {"documents":[{"region_type":"B","code":"4113510901"},{"region_type":"H","code":"4113510900"}]}
                """);

        assertThat(client.fetchAdministrativeCode(37.4, 127.1)).isEqualTo("4113510900");

        var request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).send(request.capture(), any());
        assertThat(request.getValue().method()).isEqualTo("GET");
        assertThat(request.getValue().uri().toString()).isEqualTo(
                BASE_URL + "/v2/local/geo/coord2regioncode.json?input_coord=WGS84&x=127.1&y=37.4");
        assertThat(request.getValue().headers().firstValue("Authorization")).contains("KakaoAK test-key");
        assertThat(request.getValue().timeout()).contains(Duration.ofSeconds(5));
    }

    @Test
    void failsBeforeCallingProviderWithBlankKey() {
        var unconfigured = createClient(" ");

        assertThatThrownBy(() -> unconfigured.fetchAdministrativeCode(37.4, 127.1))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.LOCATION_UNAVAILABLE));
        verifyNoInteractions(http);
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid JSON", "{\"documents\":{}}",
            "{\"documents\":[{\"region_type\":\"H\",\"code\":\"bad-code\"}]}"})
    void mapsMalformedProviderResponsesToUnavailable(String body) throws Exception {
        stubResponse(200, body);

        assertThatThrownBy(() -> client.fetchAdministrativeCode(37.4, 127.1))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.LOCATION_UNAVAILABLE));
    }

    @Test
    void mapsUpstreamHttpFailureToUnavailable() throws Exception {
        stubResponse(503, null);

        assertThatThrownBy(() -> client.fetchAdministrativeCode(37.4, 127.1))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.LOCATION_UNAVAILABLE));
    }

    @Test
    void distinguishesMissingAdministrativeCodeFromMalformedResponse() throws Exception {
        stubResponse(200, """
                {"documents":[{"region_type":"B","code":"4113510901"}]}
                """);

        assertThatThrownBy(() -> client.fetchAdministrativeCode(37.4, 127.1))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(ErrorCode.LOCATION_NOT_FOUND));
    }

    @Test
    void mapsIoFailureToUnavailableWithoutLeakingProviderDetails() throws Exception {
        when(http.<String>send(any(), any())).thenThrow(new IOException("private provider details"));

        assertThatThrownBy(() -> client.fetchAdministrativeCode(37.4, 127.1))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> {
                            assertThat(exception.code()).isEqualTo(ErrorCode.LOCATION_UNAVAILABLE);
                            assertThat(exception).hasNoCause().hasMessageNotContaining("private provider details");
                        });
    }

    @Test
    void preservesInterruptStatusWhenProviderCallIsInterrupted() throws Exception {
        when(http.<String>send(any(), any())).thenThrow(new InterruptedException());

        try {
            assertThatThrownBy(() -> client.fetchAdministrativeCode(37.4, 127.1))
                    .isInstanceOfSatisfying(ApplicationException.class,
                            exception -> assertThat(exception.code()).isEqualTo(ErrorCode.LOCATION_UNAVAILABLE));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private KakaoRegionClient createClient(String key) {
        var builder = mock(HttpClient.Builder.class);
        when(builder.connectTimeout(Duration.ofSeconds(2))).thenReturn(builder);
        when(builder.build()).thenReturn(http);
        try (var httpFactory = mockStatic(HttpClient.class)) {
            httpFactory.when(HttpClient::newBuilder).thenReturn(builder);
            return new KakaoRegionClient(key, BASE_URL, JsonMapper.builder().build());
        }
    }

    private void stubResponse(int status, String body) throws Exception {
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        when(http.<String>send(any(), any())).thenReturn(response);
    }
}
