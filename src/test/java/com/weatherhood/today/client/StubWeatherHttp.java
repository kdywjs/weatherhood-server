package com.weatherhood.today.client;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.mockito.ArgumentCaptor;

/**
 * 클라이언트 생성 시 HTTP 빌더를 대체하고 모의 전송의 응답·예외와 요청 캡처를 제공한다.
 * 실제 네트워크 연결이나 루프백 서버는 사용하지 않는다.
 */
public final class StubWeatherHttp {
    private final HttpClient client = mock(HttpClient.class);

    public <T> T constructClient(Supplier<T> factory) {
        var builder = mock(HttpClient.Builder.class, RETURNS_SELF);
        when(builder.build()).thenReturn(client);
        try (var httpClient = mockStatic(HttpClient.class)) {
            httpClient.when(HttpClient::newBuilder).thenReturn(builder);
            return factory.get();
        }
    }

    @SuppressWarnings("unchecked")
    public void respond(int status, String body, Map<String, List<String>> headers) throws Exception {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        when(response.headers()).thenReturn(HttpHeaders.of(headers, (name, value) -> true));
        when(client.<String>send(any(HttpRequest.class), any())).thenReturn(response);
    }

    public void failWith(Exception failure) throws Exception {
        when(client.<String>send(any(HttpRequest.class), any())).thenThrow(failure);
    }

    public HttpRequest sentRequest() throws Exception {
        var request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(client).<String>send(request.capture(), any());
        return request.getValue();
    }

    public void verifyNoRequests() {
        verifyNoInteractions(client);
    }
}
