/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/// Binds the `market.firms` list of firm definitions (T-0145 — formerly
/// the `MarketProperties.firms` root component and
/// `MarketProperties.Firm` nested record). The prefix is `market` because
/// the list is keyed directly under `market:`; the binder only binds the
/// declared `firms` component.
///
/// @param firms firm definitions; null when the list is absent
@ConfigurationProperties(prefix = "market")
public record FirmsProperties(
        @Nullable List<Firm> firms
) {
    /// Firm definition with nested session list. Sessions inherit the firm's
    /// identity; drop-copy and order-entry sessions under the same firm share
    /// a firmId for TCR fan-out and risk aggregation.
    ///
    /// `id` is optional -- when absent, the loader assigns a monotonic
    /// integer starting from 1. When present (e.g. from JDBC), the explicit
    /// value is used.
    ///
    /// @param name firm display name
    /// @param id optional explicit firm ID
    /// @param smpEnabled whether self-match prevention is enabled
    /// @param sessions FIX sessions belonging to this firm
    /// @param rfqDealerFirms T-0311 (RQ-11): the dealer firms (their ids) this firm's sessions may
    ///        ask for quotes, by name or by asking all; left out or empty, any dealer
    public record Firm(
            String name,
            @Nullable Integer id,
            boolean smpEnabled,
            @Nullable List<SessionsProperties.SessionConfig> sessions,
            @Nullable List<Integer> rfqDealerFirms
    ) {
        /// Canonical constructor: `@ConstructorBinding` is required because the record declares a
        /// convenience constructor; without it Spring binds nothing.
        @ConstructorBinding
        public Firm { }

        /// A firm as before T-0311: no dealer relationships.
        ///
        /// @param nameArg       firm display name
        /// @param idArg         optional explicit firm ID
        /// @param smpEnabledArg whether self-match prevention is enabled
        /// @param sessionsArg   FIX sessions belonging to this firm
        public Firm(final String nameArg, final @Nullable Integer idArg, final boolean smpEnabledArg,
                    final @Nullable List<SessionsProperties.SessionConfig> sessionsArg) {
            this(nameArg, idArg, smpEnabledArg, sessionsArg, null);
        }
    }
}
