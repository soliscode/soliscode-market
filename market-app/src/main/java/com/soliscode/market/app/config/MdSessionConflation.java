/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/// T-0259 — each market-data session's own conflation interval, from its entry in
/// `market.firms[].sessions[]` or `market.sessions.list[]` (`conflation-interval-millis`). A
/// session without one takes the venue's, `market.market-data.profile.conflation-interval-millis`.
final class MdSessionConflation {

    private final Map<String, Long> nanosByCompId;

    private MdSessionConflation(final Map<String, Long> nanosByCompIdArg) {
        this.nanosByCompId = Map.copyOf(nanosByCompIdArg);
    }

    /// Reads the sessions' settings.
    ///
    /// @param firms the firms and their sessions, or `null`
    /// @param sessions the infrastructure sessions, or `null`
    /// @return the settings
    /// @throws IllegalStateException if a session's interval is negative
    static MdSessionConflation from(final @Nullable FirmsProperties firms,
            final @Nullable SessionsProperties sessions) {
        Map<String, Long> byCompId = new HashMap<>();
        if (firms != null && firms.firms() != null) {
            for (final FirmsProperties.Firm firm : firms.firms()) {
                add(byCompId, firm.sessions(), "market.firms[" + firm.name() + "].sessions");
            }
        }
        if (sessions != null) {
            add(byCompId, sessions.list(), "market.sessions.list");
        }
        return new MdSessionConflation(byCompId);
    }

    private static void add(final Map<String, Long> byCompId,
            final @Nullable List<SessionsProperties.SessionConfig> configs, final String where) {
        if (configs == null) {
            return;
        }
        for (final SessionsProperties.SessionConfig config : configs) {
            Long millis = config.conflationIntervalMillis();
            if (millis == null) {
                continue;
            }
            if (millis < 0) {
                throw new IllegalStateException(where + "[" + config.targetCompId()
                        + "].conflation-interval-millis: " + millis + " is negative");
            }
            byCompId.put(config.targetCompId(), millis * 1_000_000L);
        }
    }

    /// A session's own interval.
    ///
    /// @param compId the session's CompID (the client's)
    /// @return the interval in nanoseconds (0 = every update), or -1 when the session has none
    long nanosFor(final String compId) {
        Long nanos = nanosByCompId.get(compId);
        return nanos == null ? -1L : nanos;
    }

    /// How many sessions have their own setting.
    ///
    /// @return the count
    int size() {
        return nanosByCompId.size();
    }
}
