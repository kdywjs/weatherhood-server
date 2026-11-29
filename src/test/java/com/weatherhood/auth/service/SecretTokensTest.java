package com.weatherhood.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Base64;
import org.junit.jupiter.api.Test;

/** 인증 토큰의 난수 인코딩과 SHA-256 다이제스트 비교를 검증한다. */
class SecretTokensTest {
    @Test
    void generatesDistinctUnpaddedBase64UrlCredentialsFrom32Bytes() {
        String first = SecretTokens.generateToken();
        String second = SecretTokens.generateToken();

        assertThat(first).matches("[A-Za-z0-9_-]{43}").isNotEqualTo(second);
        assertThat(second).matches("[A-Za-z0-9_-]{43}");
        assertThat(Base64.getUrlDecoder().decode(first)).hasSize(32);
    }

    @Test
    void matchesValidSha256DigestAndRejectsAbsentOrDifferentTokens() {
        String hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        assertThat(SecretTokens.hashToken("abc")).isEqualTo(hash);
        assertThat(SecretTokens.matchesHash("abc", hash)).isTrue();
        assertThat(SecretTokens.matchesHash("other", hash)).isFalse();
        assertThat(SecretTokens.matchesHash(null, hash)).isFalse();
    }
}
