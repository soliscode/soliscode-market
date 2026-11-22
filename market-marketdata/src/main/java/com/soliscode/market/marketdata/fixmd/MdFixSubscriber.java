/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.fixmd.spi.PluginManifest;

/// Subscribe-time helper bridging the session-layer dialect resolution to the
/// F-038 subscription registry.
///
/// At Logon time, the session-layer's `SessionDialectResolver.resolveAtLogon`
/// binds the inbound session to a `formatId`. At subscribe time
/// (`35=V MarketDataRequest`), the platform must translate that binding into a
/// dense `pluginIndex` and create a [SubscriberSnapshot] with the matching
/// state (`PENDING_SNAPSHOT` per design.md §4.4.2). This class owns that
/// translation.
///
/// **Decoupling note.** market-marketdata does not depend on market-session;
/// the dialect-resolver dependency is passed in as a `Function<String,
/// Optional<String>>` (the `SenderCompID → formatId` lookup contract from
/// `SessionDialectResolver.resolveFormatId`).
///
/// **Threading.** Subscribe / unsubscribe / disconnect run on the QFJ session
/// thread (the same thread that called `resolveAtLogon`); allocation is
/// acceptable.
public final class MdFixSubscriber {

    /// Shared empty `ApplVerID (1128)` value for non-FIXT (FIX 4.4) plugins.
    private static final byte[] EMPTY_APPL_VER_ID = new byte[0];

    private final Logger log = LoggerFactory.getLogger(MdFixSubscriber.class);

    private final MdFixPluginRegistry pluginRegistry;
    private final MdFixSubscriptionRegistry subscriptionRegistry;
    private final Function<String, Optional<String>> formatIdResolver;

    /// Creates a subscriber that resolves a per-subscription `formatId` and
    /// records subscriptions in the subscription registry.
    ///
    /// @param pluginRegistryArg       the FIX plugin registry
    /// @param subscriptionRegistryArg the subscription registry
    /// @param formatIdResolverArg     resolves a session id to its `formatId`
    public MdFixSubscriber(
            final MdFixPluginRegistry pluginRegistryArg,
            final MdFixSubscriptionRegistry subscriptionRegistryArg,
            final Function<String, Optional<String>> formatIdResolverArg) {
        this.pluginRegistry = Objects.requireNonNull(pluginRegistryArg, "pluginRegistry");
        this.subscriptionRegistry = Objects.requireNonNull(subscriptionRegistryArg, "subscriptionRegistry");
        this.formatIdResolver = Objects.requireNonNull(formatIdResolverArg, "formatIdResolver");
    }

    /// Registers a subscription for `(session, instrumentId)`. The session's
    /// bound `formatId` is resolved via the supplied dialect-resolver function;
    /// the corresponding dense plugin index is taken from the plugin registry.
    /// The newly-created [SubscriberSnapshot] is registered in
    /// `PENDING_SNAPSHOT` state — the dispatcher will flip it to `ACTIVE` after
    /// the writer sends the initial snapshot.
    ///
    /// Returns `Optional.empty()` if the session has no resolvable `formatId`
    /// (caller-side bug — a session should not be subscribing without a Logon-
    /// time binding) or if the resolved `formatId` is not loaded in the plugin
    /// registry (operator misconfiguration; covered separately at Logon by the
    /// `DIALECT_NOT_LOADED` reject path).
    ///
    /// @param session       the bound FIX session
    /// @param instrumentId  the instrument being subscribed
    /// @param mdReqId       the FIX `MDReqID (262)` from the inbound `35=V`,
    ///                      pre-encoded as ASCII bytes; the snapshot stores a
    ///                      reference (the framer reads on the writer thread)
    /// @param pluginLocalState dialect-extension state from
    ///                      `plugin.parseDialectMdReqExtensions`, or `null`
    /// @param incremental   true for an incremental (`MDUpdateType=1`) subscriber;
    ///                      false for a full-refresh/snapshot subscriber. Recorded
    ///                      on the snapshot so the convergence refresher (T-0140)
    ///                      can target full-refresh subscribers only.
    /// @return the registered snapshot, or `Optional.empty()` on resolution
    ///         failure
    public Optional<SubscriberSnapshot> subscribe(
            final Session session, final int instrumentId, final byte[] mdReqId,
            final @Nullable Object pluginLocalState, final boolean incremental) {
        return subscribe(session, instrumentId, mdReqId, pluginLocalState, incremental,
                SubscriberSnapshot.CONTENT_LEGACY);
    }

    /// As [#subscribe(Session, int, byte[], Object, boolean)], stating what the subscription
    /// receives (T-0216).
    ///
    /// @param session       the bound FIX session
    /// @param instrumentId  the instrument being subscribed
    /// @param mdReqId       the `MDReqID (262)` bytes
    /// @param pluginLocalState dialect-extension state, or `null`
    /// @param incremental   true if book updates are served as `35=X`
    /// @param content       the [SubscriberSnapshot] `CONTENT_*` bits
    /// @return the registered snapshot, or `Optional.empty()` on resolution failure
    public Optional<SubscriberSnapshot> subscribe(
            final Session session, final int instrumentId, final byte[] mdReqId,
            final @Nullable Object pluginLocalState, final boolean incremental, final int content) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(mdReqId, "mdReqId");

        final String senderCompId = session.targetCompId();
        final Optional<String> formatIdOpt = formatIdResolver.apply(senderCompId);
        if (formatIdOpt.isEmpty()) {
            log.warn("subscribe: no formatId bound to SenderCompID '{}'; skipping", senderCompId);
            return Optional.empty();
        }
        final String formatId = formatIdOpt.get();

        final int pluginIndex;
        final PluginManifest manifest;
        try {
            pluginIndex = pluginRegistry.pluginIndex(formatId);
            // Resolve the manifest by the same dense index (consistent with
            // pluginIndex above) rather than a second by-formatId lookup.
            manifest = pluginRegistry.pluginAtIndex(pluginIndex).manifest();
        } catch (final RuntimeException ex) {
            log.warn("subscribe: plugin '{}' is not loaded; rejecting subscribe for {}",
                    formatId, senderCompId);
            return Optional.empty();
        }

        // T-0034 / ADR-034: record the bound plugin's dialect framing bytes on
        // the snapshot so the writer frames the correct BeginString (8) and, for
        // a FIXT.1.1 plugin, the ApplVerID (1128). FIX 4.4 plugins yield
        // "8=FIX.4.4" with an empty ApplVerID (no 1128 emitted).
        final byte[] beginStringPrefix =
                ("8=" + manifest.beginString()).getBytes(StandardCharsets.US_ASCII);
        final byte[] applVerId = manifest.applVerId()
                .map(v -> v.getBytes(StandardCharsets.US_ASCII))
                .orElse(EMPTY_APPL_VER_ID);

        final SubscriberSnapshot snapshot = new SubscriberSnapshot(
                session, pluginIndex,
                new SessionStateHolder(SessionState.PENDING_SNAPSHOT),
                pluginLocalState, mdReqId,
                subscriptionRegistry.nextEpoch(), incremental,
                beginStringPrefix, applVerId, content);
        subscriptionRegistry.subscribe(instrumentId, snapshot);
        return Optional.of(snapshot);
    }

    /// Back-compatible overload defaulting to a full-refresh subscriber
    /// (`incremental=false`). Retained for callers that pre-date the T-0140
    /// update-type parameter.
    ///
    /// @param session       the bound FIX session
    /// @param instrumentId  the instrument being subscribed
    /// @param mdReqId       the FIX `MDReqID (262)` ASCII bytes
    /// @param pluginLocalState dialect-extension state, or `null`
    /// @return the registered snapshot, or `Optional.empty()` on resolution failure
    public Optional<SubscriberSnapshot> subscribe(
            final Session session, final int instrumentId, final byte[] mdReqId,
            final @Nullable Object pluginLocalState) {
        return subscribe(session, instrumentId, mdReqId, pluginLocalState, /*incremental=*/ false);
    }

    /// Removes the subscription for `(session, instrumentId)`. No-op if no such
    /// subscription exists.
    ///
    /// @param session      the session whose subscription to remove
    /// @param instrumentId the instrument
    public void unsubscribe(final Session session, final int instrumentId) {
        Objects.requireNonNull(session, "session");
        subscriptionRegistry.unsubscribe(instrumentId, session);
    }

    /// Removes every subscription belonging to the given session. Called on
    /// FIX `Logout` or transport disconnect.
    ///
    /// @param session the disconnecting session
    public void onSessionDisconnect(final Session session) {
        Objects.requireNonNull(session, "session");
        subscriptionRegistry.removeSession(session);
    }
}
