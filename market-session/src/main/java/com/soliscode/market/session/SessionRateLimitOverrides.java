/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/// The configured sessions' throttle overrides (Feature 027 Rule RL-3), keyed by the session's
/// CompID pair. Built at boot from the session list; each override is runtime-mutable (Rule
/// RL-19), but the set of sessions is fixed.
///
/// Thread safety: immutable map of thread-safe overrides.
public final class SessionRateLimitOverrides {

    private final Map<String, Entry> bySession;

    /// Creates the registry.
    ///
    /// @param entries the configured sessions' overrides, in configuration order
    public SessionRateLimitOverrides(final Iterable<Entry> entries) {
        Map<String, Entry> map = new LinkedHashMap<>();
        for (final Entry e : entries) {
            map.put(key(e.senderCompId(), e.targetCompId()), e);
        }
        this.bySession = Collections.unmodifiableMap(map);
    }

    /// Returns an empty registry.
    ///
    /// @return the registry
    public static SessionRateLimitOverrides none() {
        return new SessionRateLimitOverrides(java.util.List.of());
    }

    /// Returns a session's override, or `null` if the session is not configured.
    ///
    /// @param senderCompId the venue's CompID on the session
    /// @param targetCompId the client's CompID
    /// @return the override, or `null`
    public @Nullable SessionRateLimitOverride find(final String senderCompId, final String targetCompId) {
        Entry e = bySession.get(key(senderCompId, targetCompId));
        return e != null ? e.override() : null;
    }

    /// Returns the configured sessions' overrides, in configuration order.
    ///
    /// @return the entries
    public Iterable<Entry> entries() {
        return bySession.values();
    }

    private static String key(final String senderCompId, final String targetCompId) {
        return senderCompId + "->" + targetCompId;
    }

    /// One configured session's override.
    ///
    /// @param senderCompId the venue's CompID on the session
    /// @param targetCompId the client's CompID
    /// @param override the override
    /// @param boot its boot values (what a runtime RESET restores)
    public record Entry(String senderCompId, String targetCompId, SessionRateLimitOverride override,
                        SessionRateLimitOverride.Values boot) {

        /// Creates an entry whose override is seeded from its boot values.
        ///
        /// @param senderCompIdArg the venue's CompID on the session
        /// @param targetCompIdArg the client's CompID
        /// @param bootArg the boot values
        /// @return the entry
        public static Entry of(final String senderCompIdArg, final String targetCompIdArg,
                               final SessionRateLimitOverride.Values bootArg) {
            return new Entry(senderCompIdArg, targetCompIdArg, new SessionRateLimitOverride(bootArg), bootArg);
        }
    }
}
