package com.weatherhood.auth.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;

/** 공개키 응답 대역으로 Apple ID 토큰의 서명·클레임과 키 조회 실패를 검증한다. */
class AppleIdentityVerifierTest {
    private static final Instant NOW = Instant.parse("2026-11-21T03:00:00Z");
    private static final URI KEYS_URI = URI.create("https://apple.test/auth/keys");
    private static final String CLIENT_ID = "weatherhood-native-app";
    private static RSAKey signingKey;

    @BeforeAll
    static void initializeSigningKey() throws JOSEException {
        signingKey = new RSAKeyGenerator(2048).keyID("test-key").generate();
    }

    @Test
    void returnsClaimsOnlyAfterVerifyingSignatureIssuerAudienceAndDates() throws Exception {
        var verifier = verifierWithKeyResponse(HttpStatus.OK, publicKeySet());

        var identity = verifier.verifyIdentity(signedIdentity(validClaims().build(), signingKey));

        assertThat(identity.getSubject()).isEqualTo("apple-user");
        assertThat(identity.getAudience()).containsExactly(CLIENT_ID);
        assertThat(identity.getClaimAsString("nonce")).isEqualTo("device-nonce");
        assertThat(identity.getExpiresAt()).isEqualTo(NOW.plusSeconds(600));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidClaims")
    void rejectsInvalidSignedCredentials(String description, Consumer<JWTClaimsSet.Builder> invalidate)
            throws Exception {
        var verifier = verifierWithKeyResponse(HttpStatus.OK, publicKeySet());
        var claims = validClaims();
        invalidate.accept(claims);

        assertVerificationError(verifier, signedIdentity(claims.build(), signingKey),
                ErrorCode.INVALID_APPLE_CREDENTIAL);
    }

    static Stream<Arguments> invalidClaims() {
        return Stream.of(
                invalidClaim("wrong issuer", claims -> claims.issuer("https://other.test")),
                invalidClaim("missing audience", claims -> claims.audience((String) null)),
                invalidClaim("wrong audience", claims -> claims.audience("other-app")),
                invalidClaim("multiple audiences", claims -> claims.audience(List.of(CLIENT_ID, "other-app"))),
                invalidClaim("missing subject", claims -> claims.subject(null)),
                invalidClaim("blank subject", claims -> claims.subject(" ")),
                invalidClaim("oversized subject", claims -> claims.subject("a".repeat(256))),
                invalidClaim("no expiry", claims -> claims.expirationTime(null)),
                invalidClaim("at expiry", claims -> claims.expirationTime(Date.from(NOW))),
                invalidClaim("no issue time", claims -> claims.issueTime(null)),
                invalidClaim("issue equals expiry", claims -> claims.issueTime(Date.from(NOW.plusSeconds(600)))),
                invalidClaim("issue time too far ahead", claims -> claims.issueTime(Date.from(NOW.plusSeconds(61)))));
    }

    @Test
    void rejectsMalformedUnsignedAndForgedIdentities() throws Exception {
        var verifier = verifierWithKeyResponse(HttpStatus.OK, publicKeySet());
        var forgedKey = new RSAKeyGenerator(2048).keyID(signingKey.getKeyID()).generate();

        assertVerificationError(verifier, "not-a-jwt", ErrorCode.INVALID_APPLE_CREDENTIAL);
        assertVerificationError(verifier, "eyJhbGciOiJub25lIn0.e30.", ErrorCode.INVALID_APPLE_CREDENTIAL);
        assertVerificationError(verifier, signedIdentity(validClaims().build(), forgedKey),
                ErrorCode.INVALID_APPLE_CREDENTIAL);
    }

    @Test
    void distinguishesPublicKeyOutageFromInvalidCredentials() throws Exception {
        var verifier = verifierWithKeyResponse(HttpStatus.SERVICE_UNAVAILABLE, "");

        assertVerificationError(verifier, signedIdentity(validClaims().build(), signingKey),
                ErrorCode.AUTH_UNAVAILABLE);
    }

    private static Arguments invalidClaim(String description, Consumer<JWTClaimsSet.Builder> invalidate) {
        return Arguments.of(description, invalidate);
    }

    private AppleIdentityVerifier verifierWithKeyResponse(HttpStatus status, String body) {
        try (var factories = mockConstruction(JdkClientHttpRequestFactory.class, (factory, context) -> {
            var request = new MockClientHttpRequest(HttpMethod.GET, KEYS_URI);
            var response = new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), status);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            request.setResponse(response);
            when(factory.createRequest(eq(KEYS_URI), eq(HttpMethod.GET))).thenReturn(request);
        })) {
            return new AppleIdentityVerifier(KEYS_URI.toString(), CLIENT_ID, Clock.fixed(NOW, ZoneOffset.UTC));
        }
    }

    private JWTClaimsSet.Builder validClaims() {
        return new JWTClaimsSet.Builder().issuer("https://appleid.apple.com").audience(CLIENT_ID)
                .subject("apple-user").issueTime(Date.from(NOW.minusSeconds(1)))
                .expirationTime(Date.from(NOW.plusSeconds(600))).claim("nonce", "device-nonce");
    }

    private String publicKeySet() {
        return new JWKSet(signingKey.toPublicJWK()).toString();
    }

    private String signedIdentity(JWTClaimsSet claims, RSAKey key) throws JOSEException {
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    private void assertVerificationError(AppleIdentityVerifier verifier, String jwt, ErrorCode code) {
        assertThatThrownBy(() -> verifier.verifyIdentity(jwt))
                .isInstanceOfSatisfying(ApplicationException.class, error -> assertThat(error.code()).isEqualTo(code));
    }
}
