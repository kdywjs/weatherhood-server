package com.weatherhood.auth.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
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
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.authentication.builders.AuthenticationManagerBuilder;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** 모의 서블릿 요청으로 공개 경로와 세션 인증의 보안 필터 구성을 검증한다. */
class SecurityConfigurationTest {
    private final SecurityConfiguration configuration = new SecurityConfiguration();
    private final GenericApplicationContext context = new GenericApplicationContext();

    @BeforeEach
    void registerCorsConfiguration() {
        context.registerBean("corsConfigurationSource", UrlBasedCorsConfigurationSource.class);
        context.refresh();
    }

    @AfterEach
    void closeContext() {
        context.close();
    }

    @Test
    void noUsernameCanBeUsedForPasswordLogin() {
        assertThatThrownBy(() -> configuration.disabledPasswordUsers().loadUserByUsername("user"))
                .isInstanceOf(UsernameNotFoundException.class);
    }

    @Test
    void allowsPublicWeatherRequestsWithoutCreatingSessionOrAuthenticatingBearer() throws Exception {
        var sessions = mock(SessionService.class);
        var errors = mock(HandlerExceptionResolver.class);
        var request = new MockHttpServletRequest("GET", "/api/v1/weather/today");
        request.setServletPath("/api/v1/weather/today");
        var response = new MockHttpServletResponse();
        var downstream = mock(FilterChain.class);

        newFilterChain(sessions, errors).doFilter(request, response, downstream);

        verify(downstream).doFilter(argThat(served -> served instanceof HttpServletRequest httpRequest
                && request.getRequestURI().equals(httpRequest.getRequestURI())), any());
        verifyNoInteractions(sessions, errors);
        assertThat(request.getSession(false)).isNull();
    }

    @Test
    void authenticatesLogoutWithoutCsrfOrCreatingHttpSession() throws Exception {
        var sessions = mock(SessionService.class);
        var errors = mock(HandlerExceptionResolver.class);
        var identity = new SessionIdentity(UUID.randomUUID(), "saved-token-hash");
        var request = new MockHttpServletRequest("POST", "/api/v1/auth/logout");
        request.setServletPath("/api/v1/auth/logout");
        request.addHeader("Authorization", "Bearer session-token");
        var response = new MockHttpServletResponse();
        when(sessions.authenticateToken("session-token")).thenReturn(identity);

        newFilterChain(sessions, errors).doFilter(request, response, (servedRequest, servedResponse) ->
                assertThat(SecurityContextHolder.getContext().getAuthentication().getPrincipal()).isEqualTo(identity));

        verify(sessions).authenticateToken("session-token");
        verifyNoInteractions(errors);
        assertThat(request.getSession(false)).isNull();
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void rejectsAnonymousPrivateRouteThroughConfiguredEntryPointWhenBearerFilterSkips() throws Exception {
        var sessions = mock(SessionService.class);
        var errors = mock(HandlerExceptionResolver.class);
        var request = new MockHttpServletRequest("OPTIONS", "/api/v1/me/regions");
        request.setServletPath("/api/v1/me/regions");
        var response = new MockHttpServletResponse();
        var downstream = mock(FilterChain.class);

        newFilterChain(sessions, errors).doFilter(request, response, downstream);

        var error = ArgumentCaptor.forClass(ApplicationException.class);
        verify(errors).resolveException(argThat(served -> request.getRequestURI().equals(served.getRequestURI())),
                any(), isNull(), error.capture());
        assertThat(error.getValue().code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
        verifyNoInteractions(sessions, downstream);
        assertThat(request.getSession(false)).isNull();
    }

    private FilterChainProxy newFilterChain(SessionService sessions, HandlerExceptionResolver errors)
            throws Exception {
        var postProcessor = ObjectPostProcessor.<Object>identity();
        var http = new HttpSecurity(postProcessor, new AuthenticationManagerBuilder(postProcessor),
                Map.of(ApplicationContext.class, context))
                .securityContext(Customizer.withDefaults())
                .anonymous(Customizer.withDefaults());
        return new FilterChainProxy(configuration.apiSecurity(http, sessions, errors));
    }
}
