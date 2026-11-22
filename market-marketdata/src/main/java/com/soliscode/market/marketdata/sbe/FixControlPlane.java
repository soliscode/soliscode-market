/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.marketdata.spi.MdSbeChannelAccess;
import com.soliscode.market.marketdata.spi.MdSbeChannelBinding;
import com.soliscode.market.marketdata.spi.MdSbeControlPlane;
import com.soliscode.market.marketdata.spi.MdSbeFormatPlugin;
import com.soliscode.market.marketdata.spi.MdSbePluginRegistry;
import com.soliscode.market.marketdata.spi.MdSbeSnapshotProvider;

/// In-tree default {@link MdSbeControlPlane} for the F-037 SBE MD
/// subsystem. Handles subscriber authentication + entitlement +
/// subscription state + initial-snapshot delivery for the SBE feed.
///
/// **M6 scope.** This class lands the *core logic*: subscribe / unsubscribe
/// state, entitlement check (via an injected {@link Entitlements}
/// adapter), initial-snapshot delivery (via {@link MdSbeSnapshotProvider}
/// + the format-plugin's {@code onBookChanged}), and a
/// channel-access query API. The actual QFJ-FIX-acceptor wiring (a
/// `QuickFIX/J Application` impl that parses inbound `35=V`, calls into
/// `requestSubscribe`, and emits `35=Y` / subscribe-accept reply with
/// the F-037 custom tags 10000+) is a thin adapter the M6 follow-up
/// will land. The split lets unit tests verify the contract without
/// standing up a QFJ acceptor.
///
/// **Entitlement semantics.** Mirrors Feature 026 — a subscribe for
/// an instrument the firm is not authorised for is rejected. The
/// {@link Entitlements} interface is supplied by production wiring
/// (typically backed by `MembershipService` from `market-session`).
///
/// **Threading.** Subscribe / unsubscribe calls may arrive from the
/// QFJ session thread(s). State is a `ConcurrentHashMap`; snapshot
/// delivery invokes the plugin callback on the calling thread.
public final class FixControlPlane implements MdSbeControlPlane {

    /// Stable name used by the registry + control-plane lookups.
    public static final String NAME = "fix";

    /// FIX `MDReqRejReason` value used when a subscribe is denied
    /// because the subscriber's firm is not authorised for the
    /// instrument. Matches Feature 026's `MDReqRejReason.UNKNOWN_SYMBOL`
    /// (value 0); the reason text disambiguates "unknown" from
    /// "not entitled".
    public static final int MDREQ_REJ_REASON_UNAUTHORISED = 0;

    /// Marker used when the configured plugin set does not include any channel for the
    /// instrument (e.g., a sharded plugin that does not own this id). No FIX 4.4
    /// `MDReqRejReason` value describes that, so the reject carries no `281` and the reason
    /// text explains it (T-0217; this used to be `99`, which is not a FIX 4.4 value).
    public static final int MDREQ_REJ_REASON_NO_CHANNEL = -1;

    private static final Logger LOG = LoggerFactory.getLogger(FixControlPlane.class);

    private final Supplier<List<MdSbeFormatPlugin>> formatPlugins;
    private final Entitlements entitlements;
    private final MdSbeSnapshotProvider snapshotProvider;
    private final Map<String, Set<Integer>> subscriptionsBySession =
            new ConcurrentHashMap<>();
    private final AtomicBoolean started = new AtomicBoolean(false);

    /// Constructs the control plane.
    ///
    /// @param registryArg plugin registry — used to resolve plugins +
    ///                    channels at subscribe time
    /// @param entitlementsArg authorisation check; production wiring
    ///                        delegates to `MembershipService`. Tests
    ///                        pass a permissive stub.
    /// @param snapshotProviderArg adapter to fetch a current-state
    ///                            snapshot at subscribe time
    public FixControlPlane(final MdSbePluginRegistry registryArg,
                            final Entitlements entitlementsArg,
                            final MdSbeSnapshotProvider snapshotProviderArg) {
        this(registryArg::formatPlugins, entitlementsArg, snapshotProviderArg);
    }

    /// Constructs the control plane on a supplier of the format plugins (T-0232). The plugin
    /// registry holds every control plane, this one included, so a wiring that builds both
    /// cannot hand the finished registry to this constructor; it hands a supplier that is first
    /// called when a subscriber's request arrives.
    ///
    /// @param formatPluginsArg supplies the registered format plugins, at request time
    /// @param entitlementsArg authorisation check
    /// @param snapshotProviderArg adapter to fetch a current-state snapshot at subscribe time
    public FixControlPlane(final Supplier<List<MdSbeFormatPlugin>> formatPluginsArg,
                            final Entitlements entitlementsArg,
                            final MdSbeSnapshotProvider snapshotProviderArg) {
        this.formatPlugins = formatPluginsArg;
        this.entitlements = entitlementsArg;
        this.snapshotProvider = snapshotProviderArg;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        LOG.info("FixControlPlane started");
    }

    @Override
    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        subscriptionsBySession.clear();
        LOG.info("FixControlPlane stopped");
    }

    /// Handles a subscribe request from a FIX session.
    ///
    /// Flow:
    /// 1. Check entitlement — if the firm/session is not authorised
    ///    for the instrument, return a {@link SubscribeRejection} with
    ///    {@link #MDREQ_REJ_REASON_UNAUTHORISED}.
    /// 2. Resolve the channel via the plugin's router — if no plugin
    ///    has a channel for this instrument, return a rejection with
    ///    {@link #MDREQ_REJ_REASON_NO_CHANNEL}.
    /// 3. Record the subscription.
    /// 4. Invoke {@link #deliverSnapshot} — the plugin emits an
    ///    immediate `SnapshotFullRefresh` for the subscriber.
    /// 5. Return a {@link SubscribeAcceptance} carrying the channel
    ///    access info the subscriber needs (multicast endpoint, etc.)
    ///    so the FIX adapter can stamp the F-037 custom tags 10000+
    ///    on the reply.
    ///
    /// @param sessionId the FIX session identifier
    /// @param instrumentId the instrument being subscribed to
    /// @return either a {@link SubscribeAcceptance} or a
    ///         {@link SubscribeRejection}
    public SubscribeOutcome requestSubscribe(final String sessionId,
                                              final int instrumentId) {
        SubscribeRejection rejection = checkSubscribe(sessionId, instrumentId);
        if (rejection != null) {
            return rejection;
        }
        List<MdSbeChannelAccess> channels = channelsForInstrument(instrumentId);
        subscriptionsBySession
                .computeIfAbsent(sessionId, k -> ConcurrentHashMap.newKeySet())
                .add(instrumentId);
        LOG.info("FIX control plane accept: session={} instrumentId={} channels={}",
                sessionId, instrumentId, channels.size());
        // Initial snapshot is delivered out-of-band on the multicast
        // channel; the subscribe-accept reply just tells the subscriber
        // where to listen.
        deliverSnapshot(sessionId, instrumentId);
        return new SubscribeAcceptance(channels);
    }

    /// T-0232 — says whether [#requestSubscribe] would accept, without subscribing. A request
    /// naming several instruments is checked for all of them first, so that it is served whole
    /// or rejected whole.
    ///
    /// @param sessionId the FIX session identifier
    /// @param instrumentId the instrument
    /// @return the rejection the subscribe would get, or `null` if it would be accepted
    public @Nullable SubscribeRejection checkSubscribe(final String sessionId, final int instrumentId) {
        if (!entitlements.isAuthorised(sessionId, instrumentId)) {
            LOG.info("FIX control plane reject (unauthorised): session={} instrumentId={}",
                    sessionId, instrumentId);
            return new SubscribeRejection(MDREQ_REJ_REASON_UNAUTHORISED,
                    "session not authorised for instrument " + instrumentId);
        }
        if (channelsForInstrument(instrumentId).isEmpty()) {
            LOG.info("FIX control plane reject (no channel): session={} instrumentId={}",
                    sessionId, instrumentId);
            return new SubscribeRejection(MDREQ_REJ_REASON_NO_CHANNEL,
                    "no plugin channel for instrument " + instrumentId);
        }
        return null;
    }

    /// Handles an unsubscribe request. Idempotent — repeated calls for
    /// the same `(session, instrument)` are no-ops.
    ///
    /// @param sessionId the FIX session identifier
    /// @param instrumentId the instrument being unsubscribed
    public void requestUnsubscribe(final String sessionId, final int instrumentId) {
        Set<Integer> subscribed = subscriptionsBySession.get(sessionId);
        if (subscribed != null) {
            subscribed.remove(instrumentId);
            if (subscribed.isEmpty()) {
                subscriptionsBySession.remove(sessionId);
            }
        }
        LOG.info("FIX control plane unsubscribe: session={} instrumentId={}",
                sessionId, instrumentId);
    }

    @Override
    public List<MdSbeChannelAccess> channelsFor(final String sessionId) {
        // Phase 1: every authorised subscriber sees the same set of
        // channels (every plugin's channels). Sharded plugins (Phase 3)
        // produce a per-session-filtered view here.
        List<MdSbeChannelAccess> out = new ArrayList<>();
        for (final MdSbeFormatPlugin plugin : formatPlugins.get()) {
            for (final MdSbeChannelBinding binding : plugin.channels()) {
                out.add(new MdSbeChannelAccess(plugin.formatId(), plugin.schemaVersion(),
                        binding.channelName(), binding.kind(),
                        binding.endpoints()));
            }
        }
        return Collections.unmodifiableList(out);
    }

    @Override
    public void deliverSnapshot(final String sessionId, final int instrumentId) {
        // Find the snapshot for this instrument and fan it out to every
        // plugin that has a channel for the instrument.
        BookChanged snapshot = snapshotProvider.bookChangedFor(instrumentId);
        if (snapshot == null) {
            LOG.debug("FIX control plane: no snapshot available for instrumentId={}",
                    instrumentId);
            return;
        }
        for (final MdSbeFormatPlugin plugin : formatPlugins.get()) {
            String channelName = plugin.router().channelFor(instrumentId);
            if (channelName == null) {
                continue;
            }
            try {
                plugin.onBookChanged(snapshot);
            } catch (final RuntimeException e) {
                LOG.warn("Plugin {} v{} threw during initial snapshot delivery",
                        plugin.formatId(), plugin.schemaVersion(), e);
            }
        }
    }

    /// Returns a snapshot of the current subscriptions for the given
    /// session. Test + diagnostic visibility.
    ///
    /// @param sessionId the session
    /// @return unmodifiable set of subscribed instrument ids
    public Set<Integer> subscribedInstruments(final String sessionId) {
        Set<Integer> subscribed = subscriptionsBySession.get(sessionId);
        return subscribed == null
                ? Collections.emptySet()
                : Collections.unmodifiableSet(subscribed);
    }

    private List<MdSbeChannelAccess> channelsForInstrument(final int instrumentId) {
        // T-0101: a subscriber for `instrumentId` needs every channel the
        // owning plugin publishes on (live + snapshot in the F-037 default
        // plugin), not just the router-selected live channel. The router
        // acts as a "does this plugin own this instrument?" filter; once
        // a plugin claims the instrument, all of its channels are
        // advertised in the subscribe-accept reply so the subscriber can
        // tune in to each one (live multicast for incremental updates,
        // snapshot multicast for the periodic refresh, etc.).
        List<MdSbeChannelAccess> out = new ArrayList<>();
        for (final MdSbeFormatPlugin plugin : formatPlugins.get()) {
            String routerSelected = plugin.router().channelFor(instrumentId);
            if (routerSelected == null) {
                // Plugin does not own this instrument; skip.
                continue;
            }
            for (final MdSbeChannelBinding binding : plugin.channels()) {
                out.add(new MdSbeChannelAccess(
                        plugin.formatId(), plugin.schemaVersion(),
                        binding.channelName(), binding.kind(),
                        binding.endpoints()));
            }
        }
        return out;
    }

    // ---- nested types ---------------------------------------------------

    /// Authorisation adapter — production wiring delegates to
    /// `MembershipService` from the session layer.
    public interface Entitlements {
        /// Permissive entitlements — accepts every subscribe. Used by
        /// tests + by deployments running without a firm/session
        /// configuration (the venue's `market.md-sbe.control-plane.type=NONE`
        /// case in the design).
        Entitlements ALLOW_ALL = (s, i) -> true;

        /// Returns true if the session is authorised to subscribe to
        /// the given instrument.
        ///
        /// @param sessionId the session
        /// @param instrumentId the instrument
        /// @return true if authorised, false to reject the subscribe
        boolean isAuthorised(String sessionId, int instrumentId);
    }

    /// Sealed outcome of a {@link #requestSubscribe} call.
    public sealed interface SubscribeOutcome
            permits SubscribeAcceptance, SubscribeRejection { }

    /// Successful subscribe outcome. Carries the channel-access list
    /// the FIX adapter stamps into the subscribe-accept reply via the
    /// F-037 custom tags 10000+.
    ///
    /// @param channels the channel-access list granted to the subscriber
    public record SubscribeAcceptance(List<MdSbeChannelAccess> channels)
            implements SubscribeOutcome { }

    /// Rejected subscribe outcome. The FIX adapter sends a `35=Y`
    /// MarketDataRequestReject with the reason code + text.
    ///
    /// @param mdReqRejReason the `MDReqRejReason (281)` code, a single FIX 4.4 digit, or a
    ///                       negative value when the reject carries no `281`
    /// @param reasonText optional human-readable reason text, or `null`
    public record SubscribeRejection(int mdReqRejReason,
                                       @Nullable String reasonText)
            implements SubscribeOutcome { }
}
