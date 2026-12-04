/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PegTypeFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.PreTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;

import static org.mockito.Mockito.mock;

/// The FIX acceptor's [OrderEntrySessions] over a real throttle, for the tests of another
/// protocol's sessions (Feature 042, T-0443): a venue bucket of [#CAPACITY] that does not refill,
/// so that the tests decide when a message passes, and a mocked cancel on disconnect.
public final class OrderEntrySessionsFixture {

    /// The bucket's capacity: this many order-entry messages pass before the throttle acts.
    public static final int CAPACITY = 1;

    private final RateLimitSettings venue = RateLimitSettings.withDefaults(true);
    private final RateLimitChecker checker;
    private final ArtioThrottle throttle;
    private final SessionRegistry registry = new SessionRegistry();
    private final Set<Integer> otherProtocolIds = ConcurrentHashMap.newKeySet();
    private final Map<Integer, Integer> participantIds = new ConcurrentHashMap<>();
    private final Map<Integer, SessionRateLimitContext> contexts = new ConcurrentHashMap<>();
    private final CancelOnDisconnectHandler cancelOnDisconnect = mock(CancelOnDisconnectHandler.class);
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final FeatureSetHolder featureSet = new FeatureSetHolder(massCancelEnabled());
    private final ArtioOrderEntrySessions sessions;

    /// Creates the sessions with the throttle's action.
    ///
    /// @param action what the throttle does with a message over the rate
    public OrderEntrySessionsFixture(final RateLimitAction action) {
        this(action, MessageWeightTable.defaults());
    }

    /// Creates the sessions with the throttle's action and the messages' weights.
    ///
    /// @param action what the throttle does with a message over the rate
    /// @param weights the weights; the defaults do not count a mass cancel
    public OrderEntrySessionsFixture(final RateLimitAction action, final MessageWeightTable weights) {
        venue.setSessionCapacity(CAPACITY);
        venue.setSessionRefillPerSecond(0);
        venue.setAction(action);
        checker = new RateLimitChecker(weights, venue);
        throttle = new ArtioThrottle(checker);
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(venue, checker,
                SessionRateLimitOverrides.none(), 60, false, SessionRateLimitContextFactory.ExtensionDefaults.STANDARD);
        sessions = new ArtioOrderEntrySessions(nextId::getAndIncrement, otherProtocolIds, registry, null,
                participantIds, factory, contexts, throttle, cancelOnDisconnect, featureSet);
    }

    /// A catalog enabling the mass cancel, the only order-entry type the catalog gates.
    ///
    /// @return the catalog
    public static MarketFeatureSet massCancelEnabled() {
        return new MarketFeatureSet(EnumSet.noneOf(OrderTypeFeature.class), EnumSet.noneOf(TifFeature.class),
                EnumSet.noneOf(SideFeature.class), EnumSet.noneOf(PegTypeFeature.class),
                EnumSet.noneOf(ExecInstFeature.class), EnumSet.of(MassOpFeature.MASS_CANCEL),
                EnumSet.noneOf(QuoteFeature.class), EnumSet.noneOf(CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class), EnumSet.noneOf(MarketDataFeature.class),
                EnumSet.noneOf(PreTradeFeature.class), EnumSet.noneOf(SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class));
    }

    /// Returns the throttle's checker, for an order-entry core that runs step 11 with it.
    ///
    /// @return the checker
    RateLimitChecker checker() {
        return checker;
    }

    /// Returns the throttle.
    ///
    /// @return the throttle
    ArtioThrottle throttle() {
        return throttle;
    }

    /// Returns the venue's feature catalog, to change in a test.
    ///
    /// @return the catalog
    public FeatureSetHolder featureSet() {
        return featureSet;
    }

    /// T-0543: sets where the sessions' logon and logoff entries go, as the acceptor does.
    ///
    /// @param dispatcher the dispatcher to the matching shards
    public void entriesVia(final SessionDispatcher dispatcher) {
        sessions.entriesVia(dispatcher);
    }

    /// Returns the sessions.
    ///
    /// @return the sessions
    public OrderEntrySessions sessions() {
        return sessions;
    }

    /// Returns the venue's rate-limit settings, to change in a test.
    ///
    /// @return the settings
    public RateLimitSettings venue() {
        return venue;
    }

    /// Returns the mocked cancel on disconnect.
    ///
    /// @return the mock
    public CancelOnDisconnectHandler cancelOnDisconnect() {
        return cancelOnDisconnect;
    }

    /// Returns the session registry.
    ///
    /// @return the registry
    public SessionRegistry registry() {
        return registry;
    }

    /// Returns the ids of the registered sessions, which the allocator skips.
    ///
    /// @return the ids
    public Set<Integer> otherProtocolIds() {
        return otherProtocolIds;
    }

    /// Returns the rate-limit state the acceptor keeps per session id.
    ///
    /// @return the states
    public Map<Integer, SessionRateLimitContext> contexts() {
        return contexts;
    }

    /// Runs step 11 of the throttle's check for a message being processed, as the translator does.
    ///
    /// @param msgType the message's `MsgType`
    /// @param ctx the session's rate-limit state
    /// @return whether the throttle stopped the message
    public boolean check(final String msgType, final SessionRateLimitContext ctx) {
        return checker.check(msgType, ctx) != null;
    }

    /// Fills a session's bucket again, as time would.
    ///
    /// @param ctx the session's rate-limit state
    public void refill(final SessionRateLimitContext ctx) {
        ctx.tokenBucket().reset();
    }

    /// One duty cycle of the throttle: requests from other threads, then the queues' release.
    ///
    /// @return the work done
    public int dutyCycle() {
        return throttle.dutyCycle();
    }
}
