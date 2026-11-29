package com.weatherhood.auth.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.weatherhood.auth.dto.AppleTokens;
import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

/** HTTP 대역으로 Apple 토큰 교환·갱신·폐기 요청과 공급 오류 변환을 검증한다. */
class AppleAuthClientTest {
    private static final String BASE_URL = "https://apple.test";
    private static final String REFRESH_TOKEN = "refresh+/&한글";

    private final HttpClient transport = mock(HttpClient.class);
    private final AppleAuthClient client = clientWithMockTransport();

    @Test
    void exchangesCodeWithEncodedNativeClientCredentials() throws Exception {
        respond(200, """
                {"id_token":"signed-token","refresh_token":"refresh-token"}
                """);

        var tokens = client.exchangeAuthorizationCode("code+&=한글");

        assertThat(tokens).isEqualTo(new AppleTokens("signed-token", "refresh-token"));
        assertRequest("/auth/token", Map.of("grant_type", "authorization_code", "code", "code+&=한글"));
    }

    @Test
    void validatesRefreshTokenWithoutRequiringANewRefreshTokenInResponse() throws Exception {
        respond(200, """
                {"id_token":"replacement-token"}
                """);

        assertThat(client.validateRefreshToken(REFRESH_TOKEN)).isEqualTo("replacement-token");

        assertRequest("/auth/token", Map.of("grant_type", "refresh_token", "refresh_token", REFRESH_TOKEN));
    }

    @Test
    void revokesRefreshTokenAndAcceptsEmptySuccessResponse() throws Exception {
        respond(200, "");

        client.revokeRefreshToken(REFRESH_TOKEN);

        assertRequest("/auth/revoke", Map.of("token", REFRESH_TOKEN, "token_type_hint", "refresh_token"));
    }

    @ParameterizedTest
    @MethodSource("failedExchanges")
    void classifiesFailedExchangesByTransportAndProviderResponse(int status, String body, ErrorCode code)
            throws Exception {
        respond(status, body);

        assertExchangeError(code);
    }

    static Stream<Arguments> failedExchanges() {
        return Stream.of(
                Arguments.of(400, "{\"error\":\"invalid_grant\"}", ErrorCode.INVALID_APPLE_CREDENTIAL),
                Arguments.of(400, "{\"error\":\"invalid_client\"}", ErrorCode.AUTH_UNAVAILABLE),
                Arguments.of(503, "upstream failure", ErrorCode.AUTH_UNAVAILABLE),
                Arguments.of(200, "{", ErrorCode.AUTH_UNAVAILABLE),
                Arguments.of(200, "{}", ErrorCode.AUTH_UNAVAILABLE),
                Arguments.of(200, "{\"id_token\":123}", ErrorCode.AUTH_UNAVAILABLE),
                Arguments.of(200, "{\"id_token\":\" \"}", ErrorCode.AUTH_UNAVAILABLE),
                Arguments.of(200, "{\"id_token\":\"signed-token\"}", ErrorCode.AUTH_UNAVAILABLE));
    }

    @Test
    void providerRevokeErrorRemainsRetryableEvenIfBodyReportsInvalidGrant() throws Exception {
        respond(400, """
                {"error":"invalid_grant"}
                """);

        assertThatThrownBy(() -> client.revokeRefreshToken(REFRESH_TOKEN))
                .isInstanceOfSatisfying(ApplicationException.class,
                        error -> assertThat(error.code()).isEqualTo(ErrorCode.AUTH_UNAVAILABLE));
    }

    @Test
    void mapsTransportFailureToUnavailable() throws Exception {
        when(transport.<String>send(any(), any())).thenThrow(new IOException("connection ended"));

        assertExchangeError(ErrorCode.AUTH_UNAVAILABLE);
    }

    @Test
    void preservesInterruptionWhenTransportIsInterrupted() throws Exception {
        when(transport.<String>send(any(), any())).thenThrow(new InterruptedException());

        try {
            assertExchangeError(ErrorCode.AUTH_UNAVAILABLE);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private AppleAuthClient clientWithMockTransport() {
        var secret = mock(AppleClientSecret.class);
        when(secret.createClientSecret()).thenReturn("client-secret");
        var apple = new AppleAuthClient(secret, new JsonMapper(), BASE_URL, "native-client");
        ReflectionTestUtils.setField(apple, "http", transport);
        return apple;
    }

    private void respond(int status, String body) throws IOException, InterruptedException {
        @SuppressWarnings("unchecked")
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        when(transport.<String>send(any(), any())).thenReturn(response);
    }

    private void assertExchangeError(ErrorCode code) {
        assertThatThrownBy(() -> client.exchangeAuthorizationCode("code"))
                .isInstanceOfSatisfying(ApplicationException.class, error -> assertThat(error.code()).isEqualTo(code));
    }

    private void assertRequest(String path, Map<String, String> expectedParameters) throws Exception {
        var request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(transport).send(request.capture(), any());
        var captured = request.getValue();
        assertThat(captured.uri()).hasToString(BASE_URL + path);
        assertThat(captured.method()).isEqualTo("POST");
        assertThat(captured.headers().firstValue("Content-Type")).contains("application/x-www-form-urlencoded");

        String form = readBody(captured.bodyPublisher().orElseThrow());
        Map<String, String> parameters = Arrays.stream(form.split("&"))
                .map(pair -> pair.split("=", 2))
                .collect(Collectors.toMap(pair -> URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                        pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
        assertThat(parameters).hasSize(expectedParameters.size() + 2)
                .containsAllEntriesOf(expectedParameters)
                .containsEntry("client_id", "native-client")
                .containsEntry("client_secret", "client-secret");
    }

    private String readBody(HttpRequest.BodyPublisher publisher) {
        var body = new ByteArrayOutputStream();
        var completion = new CompletableFuture<String>();
        publisher.subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer buffer) {
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                body.writeBytes(bytes);
            }

            @Override
            public void onError(Throwable error) {
                completion.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                completion.complete(body.toString(StandardCharsets.UTF_8));
            }
        });
        return completion.orTimeout(2, TimeUnit.SECONDS).join();
    }
}
