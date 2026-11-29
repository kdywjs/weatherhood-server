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

final class StubWeatherHttp {
    private final HttpClient client = mock(HttpClient.class);

    <T> T constructClient(Supplier<T> factory) {
        var builder = mock(HttpClient.Builder.class, RETURNS_SELF);
        when(builder.build()).thenReturn(client);
        try (var httpClient = mockStatic(HttpClient.class)) {
            httpClient.when(HttpClient::newBuilder).thenReturn(builder);
            return factory.get();
        }
    }

    @SuppressWarnings("unchecked")
    void respond(int status, String body, Map<String, List<String>> headers) throws Exception {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        when(response.headers()).thenReturn(HttpHeaders.of(headers, (name, value) -> true));
        when(client.<String>send(any(HttpRequest.class), any())).thenReturn(response);
    }

    void failWith(Exception failure) throws Exception {
        when(client.<String>send(any(HttpRequest.class), any())).thenThrow(failure);
    }

    HttpRequest sentRequest() throws Exception {
        var request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(client).<String>send(request.capture(), any());
        return request.getValue();
    }

    void verifyNoRequests() {
        verifyNoInteractions(client);
    }
}
