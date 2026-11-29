package com.weatherhood.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.swagger.v3.oas.models.servers.Server;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.config.annotation.CorsRegistry;

/** 서버 설정 객체에서 문서 API 주소, CORS와 UTC 시계 설정을 확인한다. */
class ServerConfigurationTest {
    @Test
    void declaresPublicHttpsDevApiForDocumentation() {
        var config = new DevApiDocumentationConfiguration();

        assertThat(config.devOpenApi().getServers()).extracting(Server::getUrl)
                .containsExactly("https://weatherhood-dev-api.ansandy.co.kr");
    }

    @Test
    void allowsDocumentationOriginToUseBearerAuthorizationWithoutCredentials() {
        var registry = new TestCorsRegistry();
        new DevApiDocumentationConfiguration().addCorsMappings(registry);

        registry.assertDocumentationCors();
    }

    @Test
    void providesUtcClockIndependentOfSystemZone() {
        assertThat(new WeatherConfiguration().weatherClock().getZone()).isEqualTo(ZoneOffset.UTC);
    }

    private static class TestCorsRegistry extends CorsRegistry {
        void assertDocumentationCors() {
            assertThat(getCorsConfigurations()).containsOnlyKeys("/api/**");
            var config = getCorsConfigurations().get("/api/**");
            assertThat(config.getAllowedOrigins()).containsExactly("https://weatherhood-dev-docs.ansandy.co.kr");
            assertThat(config.getAllowedMethods()).containsExactlyInAnyOrder("GET", "POST", "PUT", "DELETE");
            assertThat(config.getAllowedHeaders()).containsExactlyInAnyOrder("Authorization", "Content-Type");
            assertThat(config.getAllowCredentials()).isFalse();
        }
    }
}
