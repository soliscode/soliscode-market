/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.dialect;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Resolves an inbound FIX session's bound plugin at Logon time.
///
/// The resolver consults three inputs:
///   - the live `SenderCompID → formatId` mapping seeded from
///     `market.md-fix.dialects.*` at boot (DIA-1) and mutated at runtime by the
///     admin command path (see `MembershipService.addSession` /
///     `updateSession` / `removeSession`);
///   - the plugin registry's catalogue, supplied as a `Function` from a format id
///     to the plugin's [DialectIdentity] so the resolver depends on neither
///     registry type. T-0181: the market-data and the order-entry paths each have
///     an instance, each over its own registry;
///   - an optional `defaultFormatId` seeded from `market.md-fix.default-dialect`:
///     when set, any SenderCompID with no explicit mapping is bound to this
///     plugin. `BeginString` and `ApplVerID` validation still runs against the
///     default plugin's manifest, so misconfiguration (e.g. a FIX.4.2 session
///     landing on a FIX.4.4 default) still surfaces a clear reject.
///
/// The resolver returns a sealed [ResolutionResult]:
///   - [ResolutionResult.BoundTo] — Logon may proceed; the platform binds the
///     QuickFIX/J session to the named plugin's dictionary;
///   - [ResolutionResult.RejectLogout] — the platform MUST send `Logout (35=5)`
///     with the supplied `reasonText` in tag 58 and refuse the session.
///
/// **Reject tokens** mirror Rule DIA-2 / DIA-3 / DIA-4 / DIA-5 wire-format
/// expectations: `INVALID_DIALECT_CONFIG: <senderCompId>`,
/// `DIALECT_NOT_LOADED: <formatId>`, `BEGINSTRING_MISMATCH: expected=… received=…`,
/// `APPLVERID_MISMATCH: expected=… received=…`.
///
/// **Runtime mutability.** Mapping mutations ([#addMapping], [#updateMapping],
/// [#removeMapping], [#setDefaultDialect]) take effect at the next Logon for
/// the affected `SenderCompID`; existing logged-in sessions retain their
/// original plugin binding until they log out and back in (consistent with the
/// existing `MembershipService` removal semantics — soft-delete with
/// live-removal handled by the session-layer's Logout path, not by this
/// resolver).
///
/// **Thread safety.** Backing map is a `ConcurrentHashMap`; the default formatId
/// is a `volatile` reference. Lookups (typical: QuickFIX/J session threads at
/// Logon) and admin-side mutations (admin command thread) are safe to interleave
/// without external synchronisation.
public final class SessionDialectResolver {

    private static final String FIXT11 = "FIXT.1.1";

    private final Logger log = LoggerFactory.getLogger(SessionDialectResolver.class);
    private final ConcurrentHashMap<String, String> senderToFormatId;
    private final Function<String, Optional<DialectIdentity>> manifestLookup;
    private volatile @Nullable String defaultFormatId;

    /// Creates a resolver from a static sender→format-id map, a manifest
    /// lookup, and an optional default format id.
    ///
    /// @param senderToFormatIdArg static SenderCompID → format-id bindings
    /// @param manifestLookupArg   resolves a format-id to its plugin's identity
    /// @param defaultFormatIdArg  fallback format id when no binding matches (nullable)
    public SessionDialectResolver(
            final Map<String, String> senderToFormatIdArg,
            final Function<String, Optional<DialectIdentity>> manifestLookupArg,
            final @Nullable String defaultFormatIdArg) {
        this.senderToFormatId = new ConcurrentHashMap<>(
                Objects.requireNonNull(senderToFormatIdArg, "senderToFormatId"));
        this.manifestLookup = Objects.requireNonNull(manifestLookupArg, "manifestLookup");
        this.defaultFormatId = normaliseDefault(defaultFormatIdArg);
    }

    private static @Nullable String normaliseDefault(final @Nullable String value) {
        if (value == null) {
            return null;
        }
        final String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /// Adds a `SenderCompID → formatId` mapping, or replaces an existing entry.
    /// Takes effect at the next Logon for the given `SenderCompID`; sessions
    /// already logged on retain their original plugin binding.
    ///
    /// @param senderCompId the FIX `SenderCompID`
    /// @param formatId     the plugin's `formatId`
    /// @return the previous `formatId` bound to this `SenderCompID`, or `null`
    public @Nullable String addMapping(final String senderCompId, final String formatId) {
        Objects.requireNonNull(senderCompId, "senderCompId");
        Objects.requireNonNull(formatId, "formatId");
        final String prev = senderToFormatId.put(senderCompId, formatId);
        if (prev == null) {
            log.info("Dialect mapping added: {} -> {}", senderCompId, formatId);
        } else if (!prev.equals(formatId)) {
            log.info("Dialect mapping updated: {}: {} -> {}", senderCompId, prev, formatId);
        }
        return prev;
    }

    /// Alias for [#addMapping(String, String)] retained for clarity at admin
    /// call sites that distinguish add vs. update.
    ///
    /// @param senderCompId the FIX `SenderCompID`
    /// @param formatId     the new plugin's `formatId`
    /// @return the previous `formatId`, or `null` if there was no prior mapping
    public @Nullable String updateMapping(final String senderCompId, final String formatId) {
        return addMapping(senderCompId, formatId);
    }

    /// Removes the mapping for the given `SenderCompID`. Takes effect at the
    /// next Logon attempt for that `SenderCompID` (subsequent Logons will be
    /// rejected with `INVALID_DIALECT_CONFIG` unless `compatDefault44` applies).
    /// Sessions already logged on are unaffected.
    ///
    /// @param senderCompId the FIX `SenderCompID`
    /// @return the removed `formatId`, or `null` if there was no mapping
    public @Nullable String removeMapping(final String senderCompId) {
        Objects.requireNonNull(senderCompId, "senderCompId");
        final String prev = senderToFormatId.remove(senderCompId);
        if (prev != null) {
            log.info("Dialect mapping removed: {} (was -> {})", senderCompId, prev);
        }
        return prev;
    }

    /// Runs the DIA-2 / DIA-3 / DIA-4 / DIA-5 checks in order. The first failure
    /// short-circuits to [ResolutionResult.RejectLogout]; otherwise the method
    /// returns [ResolutionResult.BoundTo] with the resolved manifest.
    ///
    /// @param senderCompId      `SenderCompID (49)` of the inbound Logon
    /// @param beginString       `BeginString (8)` of the inbound Logon
    /// @param defaultApplVerId  `DefaultApplVerID (1137)`; may be `null` for non-FIXT
    /// @return the resolution result
    public ResolutionResult resolveAtLogon(
            final String senderCompId,
            final String beginString,
            final @Nullable String defaultApplVerId) {
        Objects.requireNonNull(senderCompId, "senderCompId");
        Objects.requireNonNull(beginString, "beginString");

        final String configuredFormatId = senderToFormatId.get(senderCompId);
        final String formatId;
        if (configuredFormatId != null) {
            formatId = configuredFormatId;
        } else {
            final String fallback = defaultFormatId;
            if (fallback == null) {
                return new ResolutionResult.RejectLogout(
                        "INVALID_DIALECT_CONFIG: " + senderCompId);
            }
            log.debug("Default dialect: SenderCompID '{}' has no mapping; binding to '{}'",
                    senderCompId, fallback);
            formatId = fallback;
        }

        final Optional<DialectIdentity> manifestOpt = manifestLookup.apply(formatId);
        if (manifestOpt.isEmpty()) {
            return new ResolutionResult.RejectLogout(
                    "DIALECT_NOT_LOADED: " + formatId);
        }
        final DialectIdentity manifest = manifestOpt.get();

        if (!manifest.beginString().equals(beginString)) {
            return new ResolutionResult.RejectLogout(
                    "BEGINSTRING_MISMATCH: expected=" + manifest.beginString()
                            + " received=" + beginString);
        }

        if (FIXT11.equals(manifest.beginString())) {
            final Optional<String> expected = manifest.applVerId();
            if (expected.isEmpty()) {
                return new ResolutionResult.RejectLogout(
                        "INVALID_DIALECT_CONFIG: missing ApplVerID for FIXT.1.1 plugin '"
                                + formatId + "'");
            }
            if (defaultApplVerId == null || !expected.get().equals(defaultApplVerId)) {
                return new ResolutionResult.RejectLogout(
                        "APPLVERID_MISMATCH: expected=" + expected.get()
                                + " received=" + (defaultApplVerId == null ? "<absent>" : defaultApplVerId));
            }
        }

        return new ResolutionResult.BoundTo(formatId, manifest);
    }

    /// Returns the `formatId` currently bound to the given `SenderCompID`, or
    /// `Optional.empty()` if there is neither an explicit mapping nor a
    /// `defaultFormatId`. Unlike [#resolveAtLogon] this performs **no**
    /// `BeginString` or `ApplVerID` validation — those checks run at Logon
    /// time; this lookup is the cheap subscribe-time resolution used after the
    /// session is already bound.
    ///
    /// @param senderCompId the FIX `SenderCompID` (= `Session.targetCompId()`)
    /// @return the bound `formatId`, including the default-dialect fallback
    public Optional<String> resolveFormatId(final String senderCompId) {
        Objects.requireNonNull(senderCompId, "senderCompId");
        final String explicit = senderToFormatId.get(senderCompId);
        if (explicit != null) {
            return Optional.of(explicit);
        }
        return Optional.ofNullable(defaultFormatId);
    }

    /// Returns an unmodifiable live view of the current mapping table for
    /// actuator output. The view reflects subsequent mutations made through
    /// [#addMapping], [#updateMapping], or [#removeMapping]; callers MUST NOT
    /// mutate the underlying map directly.
    ///
    /// @return the `SenderCompID → formatId` mapping (live, unmodifiable view)
    public Map<String, String> mappingTable() {
        return Collections.unmodifiableMap(senderToFormatId);
    }

    /// Returns the currently configured default `formatId`, or
    /// `Optional.empty()` if no default is set.
    ///
    /// @return the default dialect, if any
    public Optional<String> defaultDialect() {
        return Optional.ofNullable(defaultFormatId);
    }

    /// Sets (or clears) the default dialect at runtime. An empty or `null`
    /// argument clears the default — subsequent unmapped Logons will be
    /// rejected with `INVALID_DIALECT_CONFIG`. Mutations take effect on the
    /// next Logon attempt; sessions already logged on are unaffected.
    ///
    /// @param formatId the new default `formatId`, or `null` / `""` to clear
    /// @return the previous default, or `null` if there was none
    public @Nullable String setDefaultDialect(final @Nullable String formatId) {
        final String previous = this.defaultFormatId;
        this.defaultFormatId = normaliseDefault(formatId);
        if (!Objects.equals(previous, this.defaultFormatId)) {
            log.info("Default dialect changed: {} -> {}", previous, this.defaultFormatId);
        }
        return previous;
    }

    /// Sealed return type of [#resolveAtLogon(String, String, String)].
    ///
    /// `BoundTo` means the session may proceed and bind to the named plugin's
    /// dictionary. `RejectLogout` means the platform MUST issue
    /// `Logout (35=5)` with `reasonText` in tag 58 and disconnect.
    public sealed interface ResolutionResult permits ResolutionResult.BoundTo, ResolutionResult.RejectLogout {

        /// Logon permitted; bind to this plugin.
        ///
        /// @param formatId the plugin's `formatId`
        /// @param manifest the bound dialect's identity
        record BoundTo(String formatId, DialectIdentity manifest) implements ResolutionResult {
            /// Validates that both the format id and manifest are present.
            public BoundTo {
                Objects.requireNonNull(formatId, "formatId");
                Objects.requireNonNull(manifest, "manifest");
            }
        }

        /// Logon refused; send `Logout` with this `reasonText` in tag 58.
        ///
        /// @param reasonText the FIX `Text (58)` payload
        record RejectLogout(String reasonText) implements ResolutionResult {
            /// Validates that the reason text is present.
            public RejectLogout {
                Objects.requireNonNull(reasonText, "reasonText");
            }
        }
    }
}
