package com.weatherhood.notification;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** 앱 전용 TLS 인증서로 APNs에 접수한다. 토큰·요청 URL은 로그에 기록하지 않는다. */
@Component
class ApplePushClient {
    private final HttpClient client;
    private final ObjectMapper mapper;
    private final String topic;

    @Autowired
    ApplePushClient(@Value("${weather.push.key-store:}") String store,
                    @Value("${auth.apple.client-id:co.kr.ansandy.weatherhood}") String topic,
                    ObjectMapper mapper) throws GeneralSecurityException, IOException {
        this(store.isBlank() ? null : createClient(Path.of(store)), topic, mapper);
    }

    ApplePushClient(HttpClient client, String topic, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
        this.topic = topic;
    }

    private static HttpClient createClient(Path file) throws GeneralSecurityException, IOException {
        KeyStore keys = KeyStore.getInstance("PKCS12");
        char[] password = new char[0];
        try (var input = Files.newInputStream(file)) {
            keys.load(input, password);
        }
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, password);
        var tls = SSLContext.getInstance("TLS");
        tls.init(managers.getKeyManagers(), null, null);
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).sslContext(tls)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private boolean isInvalidToken(String body) {
        try {
            return "BadDeviceToken".equals(mapper.readTree(body).path("reason").asString(""));
        } catch (tools.jackson.core.JacksonException invalidBody) {
            return false;
        }
    }

    boolean available() {
        return client != null;
    }

    enum Outcome { ACCEPTED, INVALID_DEVICE, RETRY, REJECTED }

    Outcome send(String token, String environment, WeatherPush message, Instant expires, String collapseId) {
        if (!available()) {
            return Outcome.RETRY;
        }
        String host = "production".equals(environment) ? "api.push.apple.com" : "api.sandbox.push.apple.com";
        var request = HttpRequest.newBuilder(URI.create("https://" + host + "/3/device/" + token))
                .timeout(Duration.ofSeconds(8)).header("apns-topic", topic).header("apns-push-type", "alert")
                .header("apns-expiration", Long.toString(expires.getEpochSecond()))
                .header("apns-collapse-id", collapseId)
                .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(message.payload()))).build();
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status == 200) {
                return Outcome.ACCEPTED;
            }
            if (status == 410 || (status == 400 && isInvalidToken(response.body()))) {
                return Outcome.INVALID_DEVICE;
            }
            return status == 429 || status >= 500 ? Outcome.RETRY : Outcome.REJECTED;
        } catch (IOException failure) {
            return Outcome.RETRY;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Outcome.RETRY;
        }
    }
}
