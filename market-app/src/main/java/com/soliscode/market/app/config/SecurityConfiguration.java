/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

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
    /// @return certificate CompID validator
    @Bean
    public CertificateCompIdValidator certificateCompIdValidator() {
        // mTLS driven by tls.require-client-cert; default conservative.
        // TODO: once CertificateCompIdValidator accepts an enabled flag,
        // derive it from AdminProperties.transport().tls().enabled().
        return new CertificateCompIdValidator(false);
    }

    /// Per-CompID auth failure throttler (Rule S-09), enforced on order-entry and drop-copy Logons
    /// (T-0280). From `market.sessions.max-auth-failures`, `auth-failure-window-seconds` and
    /// `auth-lockout-seconds`.
    ///
    /// @param sessions session policy properties
    /// @return auth failure throttler
    @Bean
    public AuthFailureThrottler authFailureThrottler(final SessionsProperties sessions) {
        return new AuthFailureThrottler(sessions.maxAuthFailures(),
                Duration.ofSeconds(sessions.authFailureWindowSeconds()),
                Duration.ofSeconds(sessions.authLockoutSeconds()));
    }
}
