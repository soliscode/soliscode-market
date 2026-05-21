package com.soliscode.market.app.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.app.MarketProperties;
import com.soliscode.market.session.AuthFailureThrottler;
import com.soliscode.market.session.CertificateCompIdValidator;
import com.soliscode.market.session.PasswordAuthenticator;

/// Wires security-related beans: TLS certificate handling, password authentication,
/// auth failure throttling, and admin REST authentication.
///
/// Provides `PasswordAuthenticator` and `CertificateCompIdValidator` as singleton
/// beans — not duplicated in `SessionConfiguration`.
@Configuration
public class SecurityConfiguration {

    /// Creates security configuration.
    public SecurityConfiguration() {}

    /// Bcrypt verifier for FIX Password (tag 554).
    /// Hashes are loaded at startup; no JDBC calls on hot path.
    ///
    /// @return password authenticator
    @Bean
    public PasswordAuthenticator passwordAuthenticator() {
        return new PasswordAuthenticator();
    }

    /// Validates CN-to-CompID binding when mTLS is enabled (Rule S-08).
    ///
    /// @param props market properties
    /// @return certificate CompID validator
    @Bean
    public CertificateCompIdValidator certificateCompIdValidator(final MarketProperties props) {
        // mTLS driven by tls.require-client-cert; default conservative.
        // TODO: once CertificateCompIdValidator accepts an enabled flag,
        // derive it from props.admin().transport().tls().enabled().
        return new CertificateCompIdValidator(false);
    }

    /// Per-CompID auth failure throttler (Rule S-09).
    /// Lockout threshold from `market.sessions.max-auth-failures`.
    ///
    /// @param props market properties
    /// @return auth failure throttler
    @Bean
    public AuthFailureThrottler authFailureThrottler(final MarketProperties props) {
        int maxFailures = props.sessions() != null ? props.sessions().maxAuthFailures() : 5;
        return new AuthFailureThrottler(maxFailures);
    }
}
