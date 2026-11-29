package com.weatherhood.auth.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.weatherhood.auth.dto.SessionIdentity;
import com.weatherhood.auth.service.SessionService;
import com.weatherhood.common.exception.ApplicationException;
import com.weatherhood.common.exception.ErrorCode;
import jakarta.servlet.FilterChain;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** 모의 서블릿 요청과 세션 서비스로 인증 헤더 검증과 주체 설정을 확인한다. */
class SessionAuthenticationFilterTest {
    private final SessionService sessions = mock(SessionService.class);
    private final HandlerExceptionResolver errors = mock(HandlerExceptionResolver.class);
    private final SessionAuthenticationFilter filter = new SessionAuthenticationFilter(sessions, errors);
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final FilterChain downstream = mock(FilterChain.class);

    @AfterEach
    void clearPrincipal() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @MethodSource("ignoredRequests")
    void skipsPublicRoutesAndPreflight(String method, String path) throws Exception {
        var request = requestTo(method, path);
        request.addHeader("Authorization", "Bearer unused-token");

        filter.doFilter(request, response, downstream);

        verify(downstream).doFilter(request, response);
        verifyNoInteractions(sessions, errors);
        assertThat(response.getHeader("Cache-Control")).isNull();
    }

    static Stream<Arguments> ignoredRequests() {
        return Stream.of(Arguments.of("GET", "/api/v1/weather/today"), Arguments.of("GET", "/api/v1/meaning"),
                Arguments.of("OPTIONS", "/api/v1/me/regions"));
    }

    @ParameterizedTest
    @MethodSource("invalidHeaders")
    void rejectsMissingDuplicateOrNonBearerHeadersBeforeSessionLookup(List<String> headers) throws Exception {
        var request = requestTo("GET", "/api/v1/me");
        headers.forEach(header -> request.addHeader("Authorization", header));

        filter.doFilter(request, response, downstream);

        var error = ArgumentCaptor.forClass(ApplicationException.class);
        verify(errors).resolveException(eq(request), eq(response), isNull(), error.capture());
        assertThat(error.getValue().code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verifyNoInteractions(sessions, downstream);
    }

    static Stream<List<String>> invalidHeaders() {
        return Stream.of(List.of(), List.of("Basic username:password"),
                List.of("Bearer first", "Bearer second"));
    }

    @Test
    void authenticatesMixedCaseBearerOnNestedPrivateUrl() throws Exception {
        var request = requestTo("GET", "/api/v1/me/regions");
        request.addHeader("Authorization", "bEaReR session-token");
        var identity = new SessionIdentity(UUID.randomUUID(), "token-hash");
        when(sessions.authenticateToken("session-token")).thenReturn(identity);

        filter.doFilter(request, response, downstream);

        var authentication = SecurityContextHolder.getContext().getAuthentication();
        assertThat(authentication.isAuthenticated()).isTrue();
        assertThat(authentication.getPrincipal()).isEqualTo(identity);
        assertThat(authentication.getCredentials()).isNull();
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        verify(downstream).doFilter(request, response);
        verifyNoInteractions(errors);
    }

    @Test
    void passesSessionFailureToCommonErrorResolverAndDoesNotContinue() throws Exception {
        var request = requestTo("POST", "/api/v1/auth/logout");
        request.addHeader("Authorization", "Bearer session-token");
        var unavailable = new ApplicationException(ErrorCode.AUTH_UNAVAILABLE);
        when(sessions.authenticateToken("session-token")).thenThrow(unavailable);

        filter.doFilter(request, response, downstream);

        verify(errors).resolveException(request, response, null, unavailable);
        verifyNoInteractions(downstream);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    private MockHttpServletRequest requestTo(String method, String path) {
        var request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        return request;
    }
}
