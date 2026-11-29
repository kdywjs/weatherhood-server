package com.weatherhood.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import java.util.Arrays;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TokenCipherTest {
    private static final String KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";

    private final TokenCipher cipher = new TokenCipher(KEY);

    @Test
    void encryptingSameTokenTwiceUsesDifferentNoncesAndPreservesUtf8() {
        String token = "refresh-한글";
        String first = cipher.encryptToken(token);
        String second = cipher.encryptToken(token);

        assertThat(first).doesNotContain(token);
        assertThat(Arrays.copyOf(Base64.getDecoder().decode(first), 12))
                .isNotEqualTo(Arrays.copyOf(Base64.getDecoder().decode(second), 12));
        assertThat(cipher.decryptToken(first)).isEqualTo(token);
        assertThat(cipher.decryptToken(second)).isEqualTo(token);
    }

    @Test
    void rejectsModifiedAuthenticationTagAndMismatchedKey() {
        String ciphertext = cipher.encryptToken("refresh-token");
        byte[] bytes = Base64.getDecoder().decode(ciphertext);
        bytes[bytes.length - 1] ^= 1;
        String tampered = Base64.getEncoder().encodeToString(bytes);
        var wrongKey = new TokenCipher("AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=");

        assertUnavailable(() -> cipher.decryptToken(tampered));
        assertUnavailable(() -> wrongKey.decryptToken(ciphertext));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "%%", "YWJj"})
    void rejectsTruncatedAndInvalidCiphertexts(String invalid) {
        assertUnavailable(() -> cipher.decryptToken(invalid));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "%%", "YWJj"})
    void rejectsInvalidAes256KeyMaterial(String invalidKey) {
        var badCipher = new TokenCipher(invalidKey);

        assertUnavailable(() -> badCipher.encryptToken("refresh-token"));
    }

    private void assertUnavailable(Runnable operation) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(ApplicationException.class,
                        error -> assertThat(error.code()).isEqualTo(ErrorCode.AUTH_UNAVAILABLE));
    }
}
