package com.weatherhood.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

class ApplePushClientTest {
    private final JsonMapper mapper = new JsonMapper();
    private final Instant expires = Instant.parse("2026-12-08T12:30:00Z");
    private final WeatherPush push = new WeatherPush("안녕", "선릉 날씨", "region", "선릉", LocalDate.of(2026, 12, 9));

    @Test
    void initializesCertificateStoreAndHandlesUnconfiguredSender(@TempDir Path directory) throws Exception {
        var store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        Path file = directory.resolve("sample.p12");
        try (var out = Files.newOutputStream(file)) {
            store.store(out, new char[0]);
        }
        assertThat(new ApplePushClient(file.toString(), "topic", mapper).available()).isTrue();
        var disabled = new ApplePushClient("", "topic", mapper);
        assertThat(disabled.send("00", "production", push, expires, "test")).isEqualTo(ApplePushClient.Outcome.RETRY);
        assertThat(new PushSchedulingConfiguration().pushScheduler().getThreadNamePrefix()).isEqualTo("weather-push-");
    }

    @Test
    @SuppressWarnings("unchecked")
    void sendsCorrectTopicHostExpirationAndClassifiesAppleResponses() throws Exception {
        var http = mock(HttpClient.class);
        var sender = new ApplePushClient(http, "co.kr.ansandy.weatherhood", mapper);
        HttpResponse<String> response = mock(HttpResponse.class);
        var captured = ArgumentCaptor.forClass(HttpRequest.class);
        when(http.send(captured.capture(), any(HttpResponse.BodyHandler.class))).thenReturn(response);
        when(response.statusCode()).thenReturn(200);
        assertThat(sender.send("aa", "production", push, expires, "test")).isEqualTo(ApplePushClient.Outcome.ACCEPTED);
        var request = captured.getValue();
        assertThat(request.uri().getHost()).isEqualTo("api.push.apple.com");
        assertThat(request.headers().firstValue("apns-topic")).contains("co.kr.ansandy.weatherhood");
        assertThat(request.headers().firstValue("apns-expiration")).contains(Long.toString(expires.getEpochSecond()));
        assertThat(push.payload()).containsEntry("targetDate", "2026-12-09").containsEntry("regionId", "region");
        when(response.body()).thenReturn("{\"reason\":\"BadDeviceToken\"}");
        when(response.statusCode()).thenReturn(400);
        assertThat(sender.send("bb", "development", push, expires, "test"))
                .isEqualTo(ApplePushClient.Outcome.INVALID_DEVICE);
        assertThat(captured.getValue().uri().getHost()).isEqualTo("api.sandbox.push.apple.com");
        when(response.body()).thenReturn("{}");
        when(response.statusCode()).thenReturn(410, 503, 429, 403);
        for (var expected : new ApplePushClient.Outcome[]{ApplePushClient.Outcome.INVALID_DEVICE,
                ApplePushClient.Outcome.RETRY, ApplePushClient.Outcome.RETRY, ApplePushClient.Outcome.REJECTED}) {
            assertThat(sender.send("bb", "production", push, expires, "test")).isEqualTo(expected);
        }
        when(http.send(any(), any(HttpResponse.BodyHandler.class)))
                .thenThrow(new IOException()).thenThrow(new InterruptedException());
        assertThat(sender.send("bb", "production", push, expires, "test")).isEqualTo(ApplePushClient.Outcome.RETRY);
        assertThat(sender.send("bb", "production", push, expires, "test")).isEqualTo(ApplePushClient.Outcome.RETRY);
        assertThat(Thread.interrupted()).isTrue();
    }
}
