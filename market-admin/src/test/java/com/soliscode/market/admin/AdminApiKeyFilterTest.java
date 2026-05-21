package com.soliscode.market.admin;

import java.io.IOException;
import java.util.List;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.market.admin.auth.AdminCredentialsStore;
import com.soliscode.market.api.Principal;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminApiKeyFilterTest {

    private static final String VALID_KEY = "secret-key-123";
    private static final String PRINCIPAL_NAME = "ops-user";

    @SuppressWarnings("NullAway")
    private AdminApiKeyFilter filter;
    @SuppressWarnings("NullAway")
    private HttpServletRequest request;
    @SuppressWarnings("NullAway")
    private HttpServletResponse response;
    @SuppressWarnings("NullAway")
    private FilterChain chain;

    @BeforeEach
    void setUp() {
        filter = new AdminApiKeyFilter(AdminCredentialsStore.singleUser(
                PRINCIPAL_NAME, VALID_KEY, List.of("VENUE_OPERATOR")));
        request = Mockito.mock(HttpServletRequest.class);
        response = Mockito.mock(HttpServletResponse.class);
        chain = Mockito.mock(FilterChain.class);
    }

    // ------------------------------------------------------------------
    // valid key
    // ------------------------------------------------------------------

    @Test
    void validKey_setsPrincipalAndContinues() throws ServletException, IOException {
        Mockito.when(request.getHeader("X-Admin-Key")).thenReturn(VALID_KEY);
        Mockito.when(request.getRequestURI()).thenReturn("/admin/health");
        Mockito.when(request.getRemoteAddr()).thenReturn("127.0.0.1");

        filter.doFilterInternal(request, response, chain);

        Mockito.verify(chain).doFilter(request, response);
        Mockito.verify(request).setAttribute(
                Mockito.eq(AdminApiKeyFilter.REQUEST_ATTRIBUTE),
                Mockito.argThat(p -> p instanceof Principal
                        && ((Principal) p).name().equals(PRINCIPAL_NAME)));
    }

    // ------------------------------------------------------------------
    // missing key → 401
    // ------------------------------------------------------------------

    @Test
    void missingKey_returns401() throws ServletException, IOException {
        Mockito.when(request.getHeader("X-Admin-Key")).thenReturn(null);
        Mockito.when(request.getRequestURI()).thenReturn("/admin/health");
        Mockito.when(request.getRemoteAddr()).thenReturn("127.0.0.1");

        filter.doFilterInternal(request, response, chain);

        Mockito.verify(response).sendError(
                Mockito.eq(HttpServletResponse.SC_UNAUTHORIZED), Mockito.anyString());
        Mockito.verify(chain, Mockito.never()).doFilter(Mockito.any(), Mockito.any());
    }

    // ------------------------------------------------------------------
    // wrong key → 401
    // ------------------------------------------------------------------

    @Test
    void wrongKey_returns401() throws ServletException, IOException {
        Mockito.when(request.getHeader("X-Admin-Key")).thenReturn("bad-key");
        Mockito.when(request.getRequestURI()).thenReturn("/admin/health");
        Mockito.when(request.getRemoteAddr()).thenReturn("127.0.0.1");

        filter.doFilterInternal(request, response, chain);

        Mockito.verify(response).sendError(
                Mockito.eq(HttpServletResponse.SC_UNAUTHORIZED), Mockito.anyString());
        Mockito.verify(chain, Mockito.never()).doFilter(Mockito.any(), Mockito.any());
    }

    // ------------------------------------------------------------------
    // shouldNotFilter
    // ------------------------------------------------------------------

    @Test
    void shouldNotFilter_adminPath_returnsFalse() {
        Mockito.when(request.getRequestURI()).thenReturn("/admin/health");
        assertThat(filter.shouldNotFilter(request)).isFalse();
    }

    @Test
    void shouldNotFilter_nonAdminPath_returnsTrue() {
        Mockito.when(request.getRequestURI()).thenReturn("/actuator/health");
        assertThat(filter.shouldNotFilter(request)).isTrue();
    }

    @Test
    void shouldNotFilter_nullPath_returnsTrue() {
        Mockito.when(request.getRequestURI()).thenReturn(null);
        assertThat(filter.shouldNotFilter(request)).isTrue();
    }

    // ------------------------------------------------------------------
    // legacy constructors
    // ------------------------------------------------------------------

    @Test
    void legacyKeyOnlyConstructor_accepts() throws ServletException, IOException {
        AdminApiKeyFilter legacyFilter = new AdminApiKeyFilter("legacy-key");
        Mockito.when(request.getHeader("X-Admin-Key")).thenReturn("legacy-key");
        Mockito.when(request.getRequestURI()).thenReturn("/admin/test");
        Mockito.when(request.getRemoteAddr()).thenReturn("127.0.0.1");

        legacyFilter.doFilterInternal(request, response, chain);

        Mockito.verify(chain).doFilter(request, response);
    }

    @Test
    void legacyNamedConstructor_accepts() throws ServletException, IOException {
        AdminApiKeyFilter legacyFilter = new AdminApiKeyFilter(
                "named-key", "named-principal", List.of("VENUE_OPERATOR"));
        Mockito.when(request.getHeader("X-Admin-Key")).thenReturn("named-key");
        Mockito.when(request.getRequestURI()).thenReturn("/admin/test");
        Mockito.when(request.getRemoteAddr()).thenReturn("127.0.0.1");

        legacyFilter.doFilterInternal(request, response, chain);

        Mockito.verify(chain).doFilter(request, response);
    }
}
