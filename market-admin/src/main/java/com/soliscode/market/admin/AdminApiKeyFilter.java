package com.soliscode.market.admin;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import com.soliscode.market.admin.auth.AdminCredential;
import com.soliscode.market.admin.auth.AdminCredentialsStore;
import com.soliscode.market.api.Principal;

/// Header-key authentication filter for the admin REST API.
///
/// Resolves incoming `X-Admin-Key` header values against an
/// `AdminCredentialsStore` and attaches a `Principal` (name + roles +
/// origin) to the servlet request under `AdminApiKeyFilter.REQUEST_ATTRIBUTE`
/// so downstream controllers can make role-based authorization decisions
/// against `ConfigKey.requiredRole`.
///
/// The store is built either from a YAML credentials file
/// (`market.admin.rest.credentials-path`, Feature 031 Phase 3) or as a
/// single-user synthetic store from the legacy Phase 2 fields
/// (`market.admin.rest.{api-key, principal-name, roles}`) when no file
/// is configured. See `AdminCredentialsStore.singleUser(...)` +
/// `AdminCredentialsStore.loadFromFile(...)`.
public class AdminApiKeyFilter extends OncePerRequestFilter {

    /// Request attribute name under which the authenticated `Principal`
    /// is exposed to downstream filters + controllers.
    public static final String REQUEST_ATTRIBUTE = "marketAdminPrincipal";

    private static final Logger log = LoggerFactory.getLogger(AdminApiKeyFilter.class);
    private static final String HEADER_NAME = "X-Admin-Key";

    private final AdminCredentialsStore store;

    /// Creates a filter backed by the given credentials store.
    ///
    /// @param storeArg the credentials store (required; may be empty to
    ///              reject every request)
    public AdminApiKeyFilter(final AdminCredentialsStore storeArg) {
        if (storeArg == null) {
            throw new IllegalArgumentException("store is required");
        }
        this.store = storeArg;
    }

    /// Legacy constructor — single API key, default
    /// `rest-admin` name, `VENUE_OPERATOR` role. Kept for
    /// backwards compatibility with Phase 2 wiring. Feature 031 Phase 3
    /// callers should construct an `AdminCredentialsStore` directly.
    ///
    /// @param expectedKey the API key value (required)
    public AdminApiKeyFilter(final String expectedKey) {
        this(AdminCredentialsStore.singleUser(
                "rest-admin", expectedKey, List.of("VENUE_OPERATOR")));
    }

    /// Legacy constructor — named single-user identity. Kept for
    /// backwards compatibility with Phase 2 wiring.
    ///
    /// @param expectedKey   the API key value
    /// @param principalName the principal name
    /// @param roles         the role list
    public AdminApiKeyFilter(final String expectedKey,
                             final String principalName,
                             final List<String> roles) {
        this(AdminCredentialsStore.singleUser(principalName, expectedKey, roles));
    }

    @Override
    protected void doFilterInternal(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final FilterChain filterChain) throws ServletException, IOException {

        String providedKey = request.getHeader(HEADER_NAME);
        Optional<AdminCredential> maybeMatch = store.findByApiKey(providedKey);
        if (maybeMatch.isEmpty()) {
            log.warn("Admin API unauthorized request from {} to {}",
                     request.getRemoteAddr(), request.getRequestURI());
            response.setHeader("WWW-Authenticate", "ApiKey");
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED,
                    "Missing or invalid " + HEADER_NAME + " header");
            return;
        }
        Principal principal = maybeMatch.get()
                .toPrincipal("rest:" + request.getRemoteAddr());
        request.setAttribute(REQUEST_ATTRIBUTE, principal);
        filterChain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilter(final HttpServletRequest request) {
        // Only filter /admin/** paths
        String path = request.getRequestURI();
        return path == null || !path.startsWith("/admin");
    }
}
