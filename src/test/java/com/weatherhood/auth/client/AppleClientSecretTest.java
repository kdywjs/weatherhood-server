package com.weatherhood.auth.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.SignedJWT;
import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** 테스트 키를 사용해 Apple 클라이언트 비밀키 서명과 설정 오류 처리를 검증한다. */
class AppleClientSecretTest {
    private static final Instant NOW = Instant.parse("2026-11-21T03:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path directory;

    @Test
    void signsFiveMinuteClientSecretWithConfiguredEllipticCurveKey() throws Exception {
        var key = new ECKeyGenerator(Curve.P_256).generate();
        var file = directory.resolve("client.p8");
        String encoded = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(key.toPrivateKey().getEncoded());
        Files.writeString(file, "-----BEGIN PRIVATE KEY-----\n" + encoded + "\n-----END PRIVATE KEY-----\n");

        var signed = SignedJWT.parse(new AppleClientSecret("team", "key", "native-app", file.toString(), CLOCK)
                .createClientSecret());

        assertThat(signed.verify(new ECDSAVerifier(key.toPublicJWK()))).isTrue();
        assertThat(signed.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.ES256);
        assertThat(signed.getHeader().getKeyID()).isEqualTo("key");
        var claims = signed.getJWTClaimsSet();
        assertThat(claims.getIssuer()).isEqualTo("team");
        assertThat(claims.getSubject()).isEqualTo("native-app");
        assertThat(claims.getAudience()).containsExactly("https://appleid.apple.com");
        assertThat(claims.getIssueTime().toInstant()).isEqualTo(NOW);
        assertThat(claims.getExpirationTime().toInstant()).isEqualTo(NOW.plusSeconds(300));
    }

    @ParameterizedTest
    @MethodSource("blankSettings")
    void rejectsMissingSigningConfiguration(String teamId, String keyId, String keyPath) {
        assertUnavailable(new AppleClientSecret(teamId, keyId, "native-app", keyPath, CLOCK));
    }

    static Stream<Arguments> blankSettings() {
        return Stream.of(Arguments.of("", "key", "key.p8"), Arguments.of("team", " ", "key.p8"),
                Arguments.of("team", "key", ""));
    }

    @Test
    void rejectsMissingKeyFileAndMalformedKeyMaterialWithoutExposingThem() throws Exception {
        var file = directory.resolve("client.p8");
        var secret = new AppleClientSecret("team", "key", "native-app", file.toString(), CLOCK);
        assertUnavailable(secret);

        Files.writeString(file, "invalid key data @");
        assertUnavailable(secret);

        Files.writeString(file, "YWJj");
        assertUnavailable(secret);
    }

    private void assertUnavailable(AppleClientSecret secret) {
        assertThatThrownBy(secret::createClientSecret)
                .isInstanceOfSatisfying(ApplicationException.class,
                        error -> assertThat(error.code()).isEqualTo(ErrorCode.AUTH_UNAVAILABLE));
    }
}
