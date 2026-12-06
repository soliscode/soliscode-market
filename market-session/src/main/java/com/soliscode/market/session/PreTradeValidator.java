/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.Notional;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PublishedTotals;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.UnavailableRefAction;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeCodes;

/// Applies business-rule pre-trade checks in the defined order (step 0 + 29 steps).
///
/// The first failure produces a rejection reason string (for FIX tag 58). Returning `null`
/// means all checks passed.
///
/// Thread safety: session thread (T1) only — no shared mutable state. Dependencies that are
/// cross-thread (e.g. `KillSwitchRegistry`, `SessionTradingStateCache`) are
/// thread-safe by their own contract.
public final class PreTradeValidator implements VenueClockAware {

    // FIX MsgType constants
    /// T-0236: the reject text for an expiry beyond `max-gtd-days`.
    static final String GTD_TOO_FAR_AHEAD = "GTD expiry exceeds max-gtd-days limit";
    /// T-0264: the refusals of an order that exceeds a limit, sent with `OrdRejReason=3` (Exceeds
    /// limit) by default ([#exceedsLimit]). Feature 004 Rules P-2 (and the peg's limit price), P-3,
    /// Q-1, Q-2, N-1, N-3 and N-4.
    static final String PRICE_BELOW_MINIMUM = "Price below minimum";
    static final String PRICE_ABOVE_MAXIMUM = "Price above maximum";
    static final String PEG_LIMIT_PRICE_BELOW_MINIMUM = "Peg limit price below minimum";
    static final String PEG_LIMIT_PRICE_ABOVE_MAXIMUM = "Peg limit price above maximum";
    static final String PRICE_OUTSIDE_BAND = "Price outside allowed price band";
    static final String QUANTITY_BELOW_MINIMUM = "Quantity below minimum";
    static final String QUANTITY_ABOVE_MAXIMUM = "Quantity above maximum";
    static final String ORDER_NOTIONAL_EXCEEDED = "Order notional exceeds maximum";
    /// T-0260: the limits on open orders (Rules N-2, N-2F; R-2 is [RestingOrderCounts#REFUSAL_PREFIX]).
    static final String OPEN_EXPOSURE_EXCEEDED = "Open exposure limit exceeded";
    static final String FIRM_OPEN_EXPOSURE_EXCEEDED = "Firm open exposure limit exceeded";
    static final String POSITION_LIMIT_EXCEEDED = "Position limit exceeded";
    static final String DAILY_VOLUME_EXCEEDED = "Daily volume limit exceeded";
    /// T-0289: the refusal of a market order whose notional cannot be judged while a notional
    /// limit applies: no collar bound, best opposite price or last trade to count it at.
    static final String MARKET_ORDER_NO_REFERENCE_PRICE = "No reference price for the market order's notional";
    /// T-0288: the refusals of an RFQ price outside the instrument's limits ([#validateRfqPrice]).
    static final String BID_PX_BELOW_MINIMUM = "BidPx below minimum";
    static final String BID_PX_ABOVE_MAXIMUM = "BidPx above maximum";
    static final String OFFER_PX_BELOW_MINIMUM = "OfferPx below minimum";
    static final String OFFER_PX_ABOVE_MAXIMUM = "OfferPx above maximum";
    private static final String INCOHERENT_ORD_TYPE_TIF = "Incoherent OrdType/TIF combination";
    private static final Set<String> EXCEEDS_LIMIT = Set.of(PRICE_BELOW_MINIMUM, PRICE_ABOVE_MAXIMUM,
            PEG_LIMIT_PRICE_BELOW_MINIMUM, PEG_LIMIT_PRICE_ABOVE_MAXIMUM, PRICE_OUTSIDE_BAND,
            QUANTITY_BELOW_MINIMUM, QUANTITY_ABOVE_MAXIMUM, ORDER_NOTIONAL_EXCEEDED, OPEN_EXPOSURE_EXCEEDED,
            FIRM_OPEN_EXPOSURE_EXCEEDED, POSITION_LIMIT_EXCEEDED, DAILY_VOLUME_EXCEEDED,
            BID_PX_BELOW_MINIMUM, BID_PX_ABOVE_MAXIMUM, OFFER_PX_BELOW_MINIMUM, OFFER_PX_ABOVE_MAXIMUM,
            MARKET_ORDER_NO_REFERENCE_PRICE);
    /// T-0289: [#orderNotional] result for a market order with no reference price.
    private static final long NO_REFERENCE = -1L;
    // Longer than any venue day (a 25-hour day when clocks go back).
    private static final long MILLIS_PER_DAY_AT_MOST = 26L * 60 * 60 * 1000;
    private static final String MSG_TYPE_CANCEL = "F";
    private static final String MSG_TYPE_CANCEL_REPLACE = "G";
    /// Read once: `OrderType.values()` copies the array at every call.
    private static final OrderType[] ORDER_TYPES = OrderType.values();

    private final LastTradePriceCache lastTradePriceCache;
    private final BestPriceCache bestPriceCache;
    private final MarketStateManager marketStateManager;
    private final SessionTradingStateCache sessionTradingStateCache;
    private final SessionRegistry sessionRegistry;
    private final KillSwitchRegistry killSwitchRegistry;
    /// T-0587 (ADR 059, section 5): the firms' breach levels, step 0's second lookup.
    private final BreachLevelStep breachLevels;
    private final MembershipService membershipService;
    private final InstrumentService instrumentService;
    private final RateLimitChecker rateLimitChecker;

    // Risk stores (nullable — null means the check is disabled)
    private final @Nullable PositionStore positionStore;
    private final @Nullable DailyVolumeStore dailyVolumeStore;
    private final @Nullable OpenOrderTrackers openOrderTracker;
    private final @Nullable FirmOpenOrderTracker firmOpenOrderTracker;
    /// T-0260: the resting-order counts; see [#setRestingOrderCounts].
    private volatile @Nullable RestingOrderCounts restingOrderCounts;
    private final @Nullable LimitResolver limitResolver;

    // Pre-trade time configuration
    private final long transactTimeStalenessMs;
    private final long transactTimeFutureSkewMs;

    // Feature 035 entry policy for auction-only order types (MOO/LOO/MOC/LOC).
    // Defaults to STRICT in legacy constructors so existing tests / wiring
    // get the conservative equities-style behaviour.
    private final EntryPolicy entryPolicy;

    // Peg order configuration (Feature 025) — set after construction; DISABLED until wired
    private PegConfig pegConfig = PegConfig.DISABLED;
    /// T-0289: each instrument's notional basis; `null` counts every instrument per unit, × 1.
    private volatile @Nullable EffectiveConfigLookup notionalBases;
    /// T-0289: the market-order collar, for a market buy's notional.
    private volatile MarketOrderCollar marketOrderCollar = MarketOrderCollar.OFF;
    /// T-0289: what a market order with no reference price counts at.
    private volatile MarketOrderNoReference marketOrderNoReference = MarketOrderNoReference.REJECT;

    // T-0219 / T-0221 — what the most recent validate() call changed in the exposure trackers:
    // whether it touched each of them, and what was tracked for the order before it did (-1 for
    // nothing). A request that is later refused, or rejected by a later step, is undone by
    // putting the order back to those. Inbound thread only.
    private boolean lastSessionExposureChanged;
    private long lastPriorSessionNotional = -1L;
    /// T-0543: what the most recent [#validate] counted against the session's open exposure.
    private long lastSessionCounted;
    private boolean lastFirmExposureChanged;
    private long lastPriorFirmNotional = -1L;
    /// T-0584: whether the last new order checked was counted in its firm's resting orders.
    private boolean lastRestingCounted;
    /// T-0584 (ADR 058): the copy of the other gateways' totals, or `null` (one gateway, or not on a
    /// cluster).
    private volatile @Nullable PublishedTotalsGuard publishedTotals;
    /// T-0584: whether the order being checked is rejected, under a rule with a limit, for a stale
    /// copy; set once for each order, before the risk checks.
    private boolean staleRejects;
    /// T-0584: the quantity and price of the order that a replace names, or -1 when not a replace.
    private long replacedQuantity = -1L;
    private long replacedPrice;
    private long replacedStopPx;

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// T-0236: how many calendar days ahead a good-till-date expiry may fall; 0 for no limit.
    private volatile int maxGtdDays;
    private volatile ZoneId venueZone = ZoneOffset.UTC;
    // The latest allowed expiry, worked out once per venue day. Inbound thread only.
    private long latestGtdExpiryMillis;
    private long latestGtdExpiryValidUntil;
    private int latestGtdExpiryForDays;

    /// Creates a validator with risk stores disabled.
    ///
    /// @param instrumentServiceArg instrument service
    /// @param lastTradePriceCacheArg last-trade price cache
    /// @param bestPriceCacheArg best bid/ask cache
    /// @param marketStateManagerArg market open/close state
    /// @param sessionTradingStateCacheArg per-instrument state
    /// @param sessionRegistryArg session metadata
    /// @param killSwitchRegistryArg kill-switch state
    /// @param membershipServiceArg firm / account entity registry (firm suspension read here)
    /// @param rateLimitCheckerArg rate limit checker
    /// @param transactTimeStalenessMsArg max age in ms
    /// @param transactTimeFutureSkewMsArg max future skew in ms
    /// @param maxRestingOrdersArg not used since T-0260: the limits are [RestingOrderCounts]'
    public PreTradeValidator(
            final InstrumentService instrumentServiceArg,
            final LastTradePriceCache lastTradePriceCacheArg,
            final BestPriceCache bestPriceCacheArg,
            final MarketStateManager marketStateManagerArg,
            final SessionTradingStateCache sessionTradingStateCacheArg,
            final SessionRegistry sessionRegistryArg,
            final KillSwitchRegistry killSwitchRegistryArg,
            final MembershipService membershipServiceArg,
            final RateLimitChecker rateLimitCheckerArg,
            final long transactTimeStalenessMsArg,
            final long transactTimeFutureSkewMsArg,
            final int maxRestingOrdersArg) {
        this(instrumentServiceArg, lastTradePriceCacheArg, bestPriceCacheArg, marketStateManagerArg,
                sessionTradingStateCacheArg, sessionRegistryArg, killSwitchRegistryArg,
                membershipServiceArg, rateLimitCheckerArg,
                null, null, null, null, null,
                transactTimeStalenessMsArg, transactTimeFutureSkewMsArg, maxRestingOrdersArg,
                EntryPolicy.STRICT);
    }

    /// Creates a validator with all dependencies including risk
    /// stores.
    ///
    /// @param instrumentServiceArg instrument service
    /// @param lastTradePriceCacheArg last-trade price cache
    /// @param bestPriceCacheArg best bid/ask cache
    /// @param marketStateManagerArg market open/close state
    /// @param sessionTradingStateCacheArg per-instrument state
    /// @param sessionRegistryArg session metadata
    /// @param killSwitchRegistryArg kill-switch state
    /// @param membershipServiceArg firm / account entity registry
    /// @param rateLimitCheckerArg rate limit checker
    /// @param positionStoreArg position store; `null` = disabled
    /// @param dailyVolumeStoreArg daily volume store; `null` = disabled
    /// @param openOrderTrackerArg open order tracker; `null` = disabled
    /// @param firmOpenOrderTrackerArg firm tracker; `null` = disabled
    /// @param limitResolverArg limit resolver; `null` = disabled
    /// @param transactTimeStalenessMsArg max age in ms
    /// @param transactTimeFutureSkewMsArg max future skew in ms
    /// @param maxRestingOrdersArg not used since T-0260: the limits are [RestingOrderCounts]'
    public PreTradeValidator(
            final InstrumentService instrumentServiceArg,
            final LastTradePriceCache lastTradePriceCacheArg,
            final BestPriceCache bestPriceCacheArg,
            final MarketStateManager marketStateManagerArg,
            final SessionTradingStateCache sessionTradingStateCacheArg,
            final SessionRegistry sessionRegistryArg,
            final KillSwitchRegistry killSwitchRegistryArg,
            final MembershipService membershipServiceArg,
            final RateLimitChecker rateLimitCheckerArg,
            final @Nullable PositionStore positionStoreArg,
            final @Nullable DailyVolumeStore dailyVolumeStoreArg,
            final @Nullable OpenOrderTrackers openOrderTrackerArg,
            final @Nullable FirmOpenOrderTracker firmOpenOrderTrackerArg,
            final @Nullable LimitResolver limitResolverArg,
            final long transactTimeStalenessMsArg,
            final long transactTimeFutureSkewMsArg,
            final int maxRestingOrdersArg) {
        this(instrumentServiceArg, lastTradePriceCacheArg, bestPriceCacheArg, marketStateManagerArg,
                sessionTradingStateCacheArg, sessionRegistryArg, killSwitchRegistryArg,
                membershipServiceArg, rateLimitCheckerArg,
                positionStoreArg, dailyVolumeStoreArg, openOrderTrackerArg, firmOpenOrderTrackerArg,
                limitResolverArg,
                transactTimeStalenessMsArg, transactTimeFutureSkewMsArg, maxRestingOrdersArg,
                EntryPolicy.STRICT);
    }

    /// Creates a validator with all dependencies including risk
    /// stores and the Feature 035 [EntryPolicy] for auction-only
    /// order types (MOO/LOO/MOC/LOC). The other constructors
    /// delegate here with [EntryPolicy#STRICT] for backward
    /// compatibility with pre-Feature-035 wiring.
    ///
    /// @param instrumentServiceArg instrument service
    /// @param lastTradePriceCacheArg last-trade price cache
    /// @param bestPriceCacheArg best bid/ask cache
    /// @param marketStateManagerArg market open/close state
    /// @param sessionTradingStateCacheArg per-instrument state
    /// @param sessionRegistryArg session metadata
    /// @param killSwitchRegistryArg kill-switch state
    /// @param membershipServiceArg firm / account entity registry
    /// @param rateLimitCheckerArg rate limit checker
    /// @param positionStoreArg position store; `null` = disabled
    /// @param dailyVolumeStoreArg daily volume store; `null` = disabled
    /// @param openOrderTrackerArg open order tracker; `null` = disabled
    /// @param firmOpenOrderTrackerArg firm tracker; `null` = disabled
    /// @param limitResolverArg limit resolver; `null` = disabled
    /// @param transactTimeStalenessMsArg max age in ms
    /// @param transactTimeFutureSkewMsArg max future skew in ms
    /// @param maxRestingOrdersArg not used since T-0260: the limits are [RestingOrderCounts]'
    /// @param entryPolicyArg venue auction-entry policy
    ///        ([EntryPolicy#STRICT] or [EntryPolicy#STAGED])
    public PreTradeValidator(
            final InstrumentService instrumentServiceArg,
            final LastTradePriceCache lastTradePriceCacheArg,
            final BestPriceCache bestPriceCacheArg,
            final MarketStateManager marketStateManagerArg,
            final SessionTradingStateCache sessionTradingStateCacheArg,
            final SessionRegistry sessionRegistryArg,
            final KillSwitchRegistry killSwitchRegistryArg,
            final MembershipService membershipServiceArg,
            final RateLimitChecker rateLimitCheckerArg,
            final @Nullable PositionStore positionStoreArg,
            final @Nullable DailyVolumeStore dailyVolumeStoreArg,
            final @Nullable OpenOrderTrackers openOrderTrackerArg,
            final @Nullable FirmOpenOrderTracker firmOpenOrderTrackerArg,
            final @Nullable LimitResolver limitResolverArg,
            final long transactTimeStalenessMsArg,
            final long transactTimeFutureSkewMsArg,
            final int maxRestingOrdersArg,
            final EntryPolicy entryPolicyArg) {
        this.instrumentService = instrumentServiceArg;
        this.lastTradePriceCache = lastTradePriceCacheArg;
        this.bestPriceCache = bestPriceCacheArg;
        this.marketStateManager = marketStateManagerArg;
        this.sessionTradingStateCache = sessionTradingStateCacheArg;
        this.sessionRegistry = sessionRegistryArg;
        this.killSwitchRegistry = killSwitchRegistryArg;
        this.breachLevels = new BreachLevelStep(killSwitchRegistryArg.logBlocks());
        this.membershipService = membershipServiceArg;
        this.rateLimitChecker = rateLimitCheckerArg;
        this.positionStore = positionStoreArg;
        this.dailyVolumeStore = dailyVolumeStoreArg;
        this.openOrderTracker = openOrderTrackerArg;
        this.firmOpenOrderTracker = firmOpenOrderTrackerArg;
        this.limitResolver = limitResolverArg;
        this.transactTimeStalenessMs = transactTimeStalenessMsArg;
        this.transactTimeFutureSkewMs = transactTimeFutureSkewMsArg;
        this.entryPolicy = entryPolicyArg;
    }

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    /// T-0236: limits how far ahead a good-till-date order's expiry may fall (F-004 Rule T-4,
    /// `market.pre-trade.max-gtd-days`). An order is rejected when its expiry is later than the
    /// end of the day `days` calendar days after today, in the venue's time zone.
    ///
    /// @param days the limit in calendar days; 0 or less for no limit
    /// @param zone the venue's time zone
    public void setMaxGtdDays(final int days, final ZoneId zone) {
        this.venueZone = zone;
        this.maxGtdDays = Math.max(0, days);
    }

    private long latestGtdExpiry(final long nowMs) {
        int days = maxGtdDays;
        if (nowMs >= latestGtdExpiryValidUntil || days != latestGtdExpiryForDays
                || nowMs < latestGtdExpiryValidUntil - MILLIS_PER_DAY_AT_MOST) {
            ZoneId zone = venueZone;
            latestGtdExpiryMillis = GtdExpiryTime.latestAllowed(nowMs, days, zone);
            latestGtdExpiryValidUntil = GtdExpiryTime.startOfDay(nowMs, 1, zone);
            latestGtdExpiryForDays = days;
        }
        return latestGtdExpiryMillis;
    }

    /// Sets the peg order configuration. Called by Spring wiring after construction.
    ///
    /// @param config the peg configuration; use `PegConfig.DISABLED` to disable peg support
    public void setPegConfig(final PegConfig config) {
        this.pegConfig = config;
    }

    /// T-0289: where each instrument's price basis and contract multiplier come from, for the
    /// notional limits.
    ///
    /// @param lookup the effective-config lookup
    public void setNotionalBasisLookup(final EffectiveConfigLookup lookup) {
        this.notionalBases = lookup;
    }

    /// T-0289: the market-order collar, for the notional of a market buy.
    ///
    /// @param collar the collar view; [MarketOrderCollar#OFF] when there is none
    public void setMarketOrderCollar(final MarketOrderCollar collar) {
        this.marketOrderCollar = collar;
    }

    /// T-0289: what a market order with no reference price counts at against the notional limits
    /// (`market.pre-trade.market-order-notional.no-reference`).
    ///
    /// @param rule the rule; REJECT by default
    public void setMarketOrderNoReference(final MarketOrderNoReference rule) {
        this.marketOrderNoReference = rule;
    }

    /// Whether the most recent [#validate] call changed what the session's exposure tracker
    /// holds for the order.
    ///
    /// @return `true` if the session tracker was changed
    public boolean lastSessionExposureChanged() {
        return lastSessionExposureChanged;
    }

    /// The order's tracked session notional before the most recent [#validate] call changed
    /// it, or -1 if it was untracked. Meaningful only when [#lastSessionExposureChanged].
    ///
    /// @return the prior session notional, or -1
    public long lastPriorSessionNotional() {
        return lastPriorSessionNotional;
    }

    /// T-0543 (ADR 056, section 2): the value that the most recent [#validate] call counted against
    /// the session's open exposure for the order: what the session's tracker now holds for it. The
    /// price behind it (a market or pegged order's reference) is not in the order, so the order's
    /// client block carries the value.
    ///
    /// @return the counted value, or 0 if the call counted none (no exposure limit applies)
    public long lastSessionCounted() {
        return lastSessionCounted;
    }

    /// Whether the most recent [#validate] call changed what the firm's exposure tracker holds
    /// for the order.
    ///
    /// @return `true` if the firm tracker was changed
    public boolean lastFirmExposureChanged() {
        return lastFirmExposureChanged;
    }

    /// The order's tracked firm notional before the most recent [#validate] call changed it,
    /// or -1 if it was untracked. Meaningful only when [#lastFirmExposureChanged].
    ///
    /// @return the prior firm notional, or -1
    public long lastPriorFirmNotional() {
        return lastPriorFirmNotional;
    }

    /// Puts the exposure trackers back to what they held for the order before the most recent
    /// [#validate] call (T-0221). Used when a later check of the same call rejects the order.
    private void undoExposure(final long orderId, final int firmId) {
        if (lastFirmExposureChanged && firmOpenOrderTracker != null) {
            firmOpenOrderTracker.restoreOrder(firmId, orderId, lastPriorFirmNotional);
            lastFirmExposureChanged = false;
        }
        if (lastSessionExposureChanged && openOrderTracker != null) {
            openOrderTracker.restoreOrder(orderId, lastPriorSessionNotional);
            lastSessionExposureChanged = false;
        }
    }

    /// Step 11 alone (Feature 027): the message-rate throttle, and for orders the order-to-trade
    /// ratio check. The cancel and RFQ translations call it at their own checks, before anything
    /// they change; [#validate] calls it for orders.
    ///
    /// @param msgType the FIX `MsgType`
    /// @param rateLimitCtx the session's rate-limit state; `null` passes
    /// @return `null` if the message passes, else its rejection's `Text` (see [RateLimitChecker#check])
    public @Nullable String rateLimitStep(final String msgType, final @Nullable SessionRateLimitContext rateLimitCtx) {
        return rateLimitChecker != null ? rateLimitChecker.check(msgType, rateLimitCtx) : null;
    }

    /// Validates an order against all pre-trade rules.
    ///
    /// The checks run in the order their steps are numbered in Feature 004; each group is a method
    /// of its own below. A cancel (`MsgType=F`) is checked only for the message rate (step 11).
    ///
    /// @param ctx the order context with session-level fields
    /// @param instrumentId the target instrument
    /// @param rateLimitCtx per-session rate-limit state; `null` = rate limiting disabled
    /// @param msgType FIX MsgType string; used at step 11
    /// @param firmId integer firmId from SessionRegistry; 0 = none
    /// @param senderCompId the FIX SenderCompID for this session
    /// @param restingOrderCount not used since T-0260: the counts are [RestingOrderCounts]'
    ///        (see [#setRestingOrderCounts])
    /// @param transactTimeMs TransactTime from the FIX message in epoch milliseconds
    ///
    /// @return `null` if valid; rejection reason string (for FIX tag 58) if invalid
    public @Nullable String validate(
            final OrderContext ctx,
            final int instrumentId,
            final @Nullable SessionRateLimitContext rateLimitCtx,
            final String msgType,
            final int firmId,
            final String senderCompId,
            final int restingOrderCount,
            final long transactTimeMs) {
        String rejection = validateSteps(ctx, instrumentId, rateLimitCtx, msgType, firmId, transactTimeMs);
        if (rejection == null) {
            breachLevels.admitted(); // T-0587: a throttled firm's last admitted request
        }
        return rejection;
    }

    /// T-0587 review: the request this validator admitted last could not be dispatched, and is refused
    /// as not processed: what admitting it changed of a throttled firm's last admitted time is put back,
    /// so that the request's retry is not throttled ([BreachLevelStep#notDispatched]). The order-entry
    /// thread, before its next check.
    public void notDispatched() {
        breachLevels.notDispatched();
    }

    /// T-0587: the breach-level step for a cancel (Feature 020's step 0; ADR 059, section 5): only
    /// `halt` refuses one. The cancel translations call it before the rate limit.
    ///
    /// @param firmId the order's firm, 0 for none
    /// @return `null` if the cancel passes, else its refusal's text
    public @Nullable String breachCancelStep(final int firmId) {
        return breachLevels.check(firmId, true);
    }

    /// T-0587: [#breachCancelStep] for a cancel of an order, refused with an `OrderCancelReject`
    /// (`CxlRejReason` 99) when the order's firm is halted.
    ///
    /// @param order the order the cancel names
    /// @param rejects where the refusal goes
    /// @return whether the cancel was refused
    boolean haltedCancelRefused(final MutableOrderContext order, final RejectSink rejects) {
        String halted = breachCancelStep(order.firmId());
        if (halted == null) {
            return false;
        }
        rejects.rejectCancel(OeCodes.CXL_REJ_OTHER, order, halted);
        return true;
    }

    /// T-0587: the breach-level step, for its clock (tests).
    ///
    /// @return the step
    BreachLevelStep breachLevels() {
        return breachLevels;
    }

    private @Nullable String validateSteps(final OrderContext ctx, final int instrumentId,
            final @Nullable SessionRateLimitContext rateLimitCtx, final String msgType, final int firmId,
            final long transactTimeMs) {
        lastSessionExposureChanged = false;
        lastPriorSessionNotional = -1L;
        lastSessionCounted = 0L;
        lastFirmExposureChanged = false;
        lastPriorFirmNotional = -1L;
        lastRestingCounted = false;
        // Cancel requests pass every check but the rate limit, the kill switch included.
        boolean isCancel = MSG_TYPE_CANCEL.equals(msgType);

        if (!isCancel) {
            String entryRejection = entryChecks(ctx, instrumentId, firmId, transactTimeMs);
            if (entryRejection != null) {
                return entryRejection;
            }
        } else {
            String halted = breachLevels.check(firmId, true); // T-0587: a halted firm's cancel
            if (halted != null) {
                return halted;
            }
        }

        // Step 10: Duplicate ClOrdID checked by FIXTranslator before calling validator

        // Step 11: Message rate limit (Feature 027). A throttled message's outcome is on
        // rateLimitCtx (RateLimitChecker.throttled), and its caller sends nothing for it.
        String rateLimitRejection = rateLimitStep(msgType, rateLimitCtx);
        if (rateLimitRejection != null) {
            return rateLimitRejection;
        }

        // Step 12: Max concurrent resting orders (Rule R-2). T-0260: counted last, in step 30,
        // once every other check has passed, so that a refused order is never counted.

        // Steps 13–30: Price, quantity and limit checks for new orders and cancel/replace
        if (isCancel) {
            return null;
        }
        return limitChecks(ctx, instrumentId, firmId, MSG_TYPE_CANCEL_REPLACE.equals(msgType));
    }

    /// The checks of an order before the rate limit: steps 0 to 9c.
    private @Nullable String entryChecks(final OrderContext ctx, final int instrumentId, final int firmId,
            final long transactTimeMs) {
        String rejection = orderShapeChecks(ctx, instrumentId, firmId);
        if (rejection == null) {
            rejection = instrumentChecks(ctx, instrumentId);
        }
        if (rejection == null) {
            rejection = participantChecks(ctx, instrumentId, firmId, transactTimeMs);
        }
        if (rejection == null) {
            rejection = phaseChecks(ctx, instrumentId);
        }
        return rejection;
    }

    /// Steps 0, 1a, the Feature 035 coherence and phase gates, 1, 5a and 6a.
    private @Nullable String orderShapeChecks(final OrderContext ctx, final int instrumentId, final int firmId) {
        boolean pegged = ctx.pegType() != PegType.NONE.wireValue();

        // Step 0: Kill switch block
        if (killSwitchRegistry.isBlocked(ctx.sessionId(), firmId, ctx.accountId())) {
            return "Kill switch active: order entry blocked";
        }
        // Step 0, T-0587 (ADR 059, section 5): the firm's breach level
        String breach = breachLevels.check(firmId, false);
        if (breach != null) {
            return breach;
        }

        // Step 1a: peg orders rejected when peg is globally disabled
        if (pegged && !pegConfig.enabled()) {
            return "Peg orders not enabled";
        }

        // Feature 035: auction TIF / OrdType coherence (post-translation
        // internal coherence — the FIXTranslator already handled the
        // legacy wire-form coherence). Runs before the catalog TIF
        // gate so the OrdRejReason=11 reject is precise.
        String coherence = validateAuctionTifOrdTypeCoherence(ctx.orderType(), ctx.timeInForce(), ctx.price());
        if (coherence != null) {
            return coherence;
        }

        // Step 1: TimeInForce supported
        if (!isTifSupported(ctx.timeInForce())) {
            return "Unsupported TimeInForce";
        }

        // Feature 035: auction phase-acceptance gate. Under STRICT,
        // MOO/LOO are accepted only during PRE_OPEN or
        // OPENING_AUCTION-COLLECTING; MOC/LOC analogously for closing.
        // Under STAGED, the matching layer performs routing/holding so
        // this gate is a no-op.
        String phaseReject = validateAuctionPhaseAcceptance(ctx.orderType(), instrumentId, entryPolicy);
        if (phaseReject != null) {
            return phaseReject;
        }
        return pegged ? pegShapeChecks(ctx) : null;
    }

    /// Steps 5a and 6a, for a peg order.
    private static @Nullable String pegShapeChecks(final OrderContext ctx) {
        // Step 5a: peg orders do not support IOC or FOK
        int tif = ctx.timeInForce();
        if (tif == 3 || tif == 4) {
            return "Peg orders do not support IOC or FOK";
        }

        // Step 6a: peg not supported for market, stop, or stop-limit orders
        int orderType = ctx.orderType();
        if (orderType == 1 || orderType == 4 || orderType == 5) {
            return "Peg not supported for this order type";
        }
        return null;
    }

    /// Steps 2, 3, 9a, 9b and 3.5: the instrument known, open to order entry and trading.
    private @Nullable String instrumentChecks(final OrderContext ctx, final int instrumentId) {
        // Step 2: Instrument trading mode
        Instrument instCfg = instrumentService.findInstrument(instrumentId).orElse(null);
        if (instCfg == null) {
            return "Unknown instrument";
        }
        if (!isModeAllowingOrderEntry(instCfg)) {
            return "Instrument does not allow order entry in current trading mode";
        }

        // Step 3: Instrument trading state
        TradingState state = sessionTradingStateCache.getState(instrumentId);
        if (state == TradingState.HALTED || state == TradingState.SUSPENDED
                || state == TradingState.CLOSED) {
            return "Instrument not available for trading: " + state;
        }
        if (ctx.pegType() != PegType.NONE.wireValue()) {
            String pegRejection = pegPhaseChecks(ctx, instrumentId, state);
            if (pegRejection != null) {
                return pegRejection;
            }
        }

        // Step 3.5: Service-layer instrument halt / suspend check via InstrumentService.
        // Distinct from step 3 (matching-engine TradingState in SessionTradingStateCache).
        Instrument inst = instrumentService.findInstrument(instrumentId).orElse(null);
        if (inst != null && inst.halted()) {
            return "Instrument halted";
        }
        if (inst != null && inst.suspended()) {
            return "Instrument suspended";
        }
        return null;
    }

    /// Steps 9a and 9b, for a peg order.
    private @Nullable String pegPhaseChecks(final OrderContext ctx, final int instrumentId, final TradingState state) {
        // Step 9a: peg order rejected in non-continuous phase when REJECT action is configured
        if (state != TradingState.CONTINUOUS && pegConfig.nonContPhaseAction() == NonContPhaseAction.REJECT) {
            return "Peg orders not permitted in current market phase";
        }

        // Step 9b: peg reference price unavailable when REJECT action is configured.
        // T-0065: LAST_PEG reads from `LastTradePriceCache` rather
        // than the BBO. The other peg types fall through to
        // `BestPriceCache.isPriceAvailable`.
        if (pegConfig.unavailableRefAction() != UnavailableRefAction.REJECT) {
            return null;
        }
        boolean refAvailable;
        if (ctx.pegType() == PegType.LAST_PEG.wireValue()) {
            refAvailable = lastTradePriceCache.getLastPrice(instrumentId) > 0;
        } else {
            refAvailable = bestPriceCache.isPriceAvailable(ctx.pegType(), ctx.side(), instrumentId);
        }
        return refAvailable ? null : "Reference price unavailable for peg order";
    }

    /// Steps 4 to 8: the firm, the participant's authorisation, the transact time, the trading
    /// hours and the good-till-date expiry.
    private @Nullable String participantChecks(final OrderContext ctx, final int instrumentId, final int firmId,
            final long transactTimeMs) {
        // Step 4: Firm suspended — looked up via MembershipService. Suspension
        // is keyed on firmId rather than SenderCompID per ADR 015 §ParticipantService;
        // a firm with multiple sessions is suspended at the firm level.
        if (isFirmSuspended(firmId)) {
            return "Firm suspended";
        }

        // Step 5: Participant authorized for symbol
        if (!sessionRegistry.isAuthorizedForInstrument(ctx.sessionId(), instrumentId)) {
            return "Participant not authorized for instrument";
        }

        // Step 6: TransactTime staleness / future
        long nowMs = venueClock.millis();
        if (nowMs - transactTimeMs > transactTimeStalenessMs) {
            return "TransactTime too old";
        }
        if (transactTimeMs - nowMs > transactTimeFutureSkewMs) {
            return "TransactTime too far in the future";
        }

        // Step 7: Trading hours (market open check)
        if (!marketStateManager.isOpen()) {
            return "Market not open for trading";
        }
        return gtdChecks(ctx);
    }

    /// Step 8: a GTD expiry in the future and within bounds.
    private @Nullable String gtdChecks(final OrderContext ctx) {
        if (ctx.gtdExpireAt() <= 0) {
            return null;
        }
        long nowMs = venueClock.millis();
        if (ctx.gtdExpireAt() <= nowMs) {
            return "GTD expiry is in the past";
        }
        // T-0236 (Rule T-4): not further ahead than max-gtd-days allows.
        if (maxGtdDays > 0 && ctx.gtdExpireAt() > latestGtdExpiry(nowMs)) {
            return GTD_TOO_FAR_AHEAD;
        }
        return null;
    }

    /// Step 9 (market phase / order type compatibility) and step 9c (PDI).
    private @Nullable String phaseChecks(final OrderContext ctx, final int instrumentId) {
        TradingState phaseState = sessionTradingStateCache.getState(instrumentId);
        // PRE_OPEN, *_AUCTION, PRE_CLOSE: only LIMIT orders may rest in the book.
        // Auction-only order types (MOO/LOO/MOC/LOC, Feature 035) also
        // rest in the book during their collecting window — the
        // dedicated phase-acceptance gate above has already vetted
        // them, so they pass through this gate.
        // Market/IOC/FOK/STOP/STOP_LIMIT require active matching and are always rejected
        // in collecting phases. CONTINUOUS and POST_CLOSE permit all order types.
        int ot = ctx.orderType();
        if (!phaseState.matchingActive() && phaseState.acceptsLimitOrders()
                && ot != OrderType.LIMIT.wireValue() && !isAuctionOnly(ot)) {
            return "Order type not permitted in current market phase: " + phaseState;
        }
        return (ctx.execInst() & ExecInstFlags.PDI) != 0 ? pdiChecks(ctx, instrumentId) : null;
    }

    private static boolean isAuctionOnly(final int orderType) {
        return orderType == OrderType.MOO.wireValue()
                || orderType == OrderType.LOO.wireValue()
                || orderType == OrderType.MOC.wireValue()
                || orderType == OrderType.LOC.wireValue();
    }

    /// Step 9c: PDI (Participate Don't Initiate, ExecInst='6') — order must
    /// not aggress into a resting opposite. Market/IOC/FOK/STOP cross by
    /// construction so PDI is incompatible. Limit orders are checked
    /// against the cached best bid/ask: a buy must be strictly below the
    /// best ask, a sell must be strictly above the best bid.
    private @Nullable String pdiChecks(final OrderContext ctx, final int instrumentId) {
        int orderType = ctx.orderType();
        boolean nonRestingType = orderType == OrderType.MARKET.wireValue()
                || orderType == OrderType.IOC.wireValue()
                || orderType == OrderType.FOK.wireValue()
                || orderType == OrderType.STOP.wireValue();
        if (nonRestingType) {
            return "PDI ExecInst incompatible with order type";
        }
        long limitPx = ctx.price();
        if (limitPx <= 0) {
            return null;
        }
        if (ctx.side() == 0) {
            long bestAsk = bestPriceCache.getBestAsk(instrumentId);
            return bestAsk > 0 && limitPx >= bestAsk ? "PDI buy would aggress into resting ask" : null;
        }
        long bestBid = bestPriceCache.getBestBid(instrumentId);
        return bestBid > 0 && limitPx <= bestBid ? "PDI sell would aggress into resting bid" : null;
    }

    /// Steps 8a and 13 to 30, for a new order or a cancel/replace that passed the rate limit.
    private @Nullable String limitChecks(final OrderContext ctx, final int instrumentId, final int firmId,
            final boolean isCancelReplace) {
        Instrument instCfg = instrumentService.findInstrument(instrumentId).orElse(null);
        if (instCfg == null) {
            return "Unknown instrument";
        }
        String rejection = priceChecks(ctx, instCfg);
        if (rejection == null && ctx.pegType() != PegType.NONE.wireValue()) {
            rejection = pegPriceChecks(ctx, instCfg);
        }
        if (rejection == null) {
            rejection = quantityChecks(ctx, instCfg);
        }
        if (rejection == null) {
            rejection = riskChecks(ctx, instCfg, instrumentId, firmId, isCancelReplace);
        }
        return rejection;
    }

    /// Steps 8a and 13 to 16: the peg type enabled, and the price present when required, a
    /// multiple of the tick, within the instrument's bounds and its price band.
    private @Nullable String priceChecks(final OrderContext ctx, final Instrument instCfg) {
        // Step 8a: peg type must be in the instrument's enabled-types set
        if (ctx.pegType() != PegType.NONE.wireValue()
                && !pegConfig.enabledTypes().contains(ctx.pegType())) {
            return "Peg type not supported on this instrument";
        }

        long price = ctx.price();
        // Feature 035 cross-feature edit (F-004 P-1/P-2/P-3
        // applicability gate): consult OrderType.requiresParticipantPrice
        // so LOO/LOC pick up the price-band / price-bound checks and
        // MOO/MOC stay exempt.
        boolean carriesPrice = price > 0;

        // Step 13: Positive price guard / required-price guard
        if (price < 0) {
            return "Price must not be negative";
        }
        if (!carriesPrice) {
            return requiresParticipantPriceForWire(ctx.orderType()) ? "Price required for this order type" : null;
        }
        String rejection = priceBounds(instCfg, price);

        // Step 16: Price band check
        if (rejection == null && instCfg.priceBandEnabled()) {
            rejection = checkPriceBand(instCfg, ctx.side(), price);
        }
        return rejection;
    }

    /// Steps 14 and 15, for an order that carries a price: a multiple of the tick, and within the
    /// instrument's minimum and maximum.
    private static @Nullable String priceBounds(final Instrument instCfg, final long price) {
        // Step 14: Tick-size conformance (only when a price is present)
        if (instCfg.tickSize() > 0 && price % instCfg.tickSize() != 0) {
            return "Price not a multiple of tick size";
        }

        // Step 15: Absolute price bounds (only when a price is present)
        if (instCfg.minPrice() > 0 && price < instCfg.minPrice()) {
            return PRICE_BELOW_MINIMUM;
        }
        if (instCfg.maxPrice() > 0 && price > instCfg.maxPrice()) {
            return PRICE_ABOVE_MAXIMUM;
        }
        return null;
    }

    /// Steps 10a (the peg offset mode) and 11a (the peg's limit price), for a peg order.
    private @Nullable String pegPriceChecks(final OrderContext ctx, final Instrument instCfg) {
        // Step 10a: peg offset mode validation
        OffsetMode offsetMode = pegConfig.offsetMode();
        if (offsetMode == OffsetMode.NO_OFFSET && ctx.pegOffset() != 0) {
            return "Peg offset not permitted in NO_OFFSET mode";
        }
        if (offsetMode == OffsetMode.POSITIVE_ONLY && ctx.pegOffset() < 0) {
            return "Negative peg offset not permitted in POSITIVE_ONLY mode";
        }

        // Step 11a: peg limit price (cap) validation
        long capPrice = ctx.pegLimitPrice();
        if (capPrice == 0L) {
            return null;
        }
        if (instCfg.tickSize() > 0 && capPrice % instCfg.tickSize() != 0) {
            return "Peg limit price not a multiple of tick size";
        }
        if (instCfg.minPrice() > 0 && capPrice < instCfg.minPrice()) {
            return PEG_LIMIT_PRICE_BELOW_MINIMUM;
        }
        if (instCfg.maxPrice() > 0 && capPrice > instCfg.maxPrice()) {
            return PEG_LIMIT_PRICE_ABOVE_MAXIMUM;
        }
        // Step 17: Stop price sanity (handled in matching layer for stop orders)
        return null;
    }

    /// Steps 18 to 22: the quantity's bounds and lot, MinQty and the iceberg's DisplayQty.
    private static @Nullable String quantityChecks(final OrderContext ctx, final Instrument instCfg) {
        long qty = ctx.quantity();
        // Step 18: Minimum quantity
        if (instCfg.minQty() > 0 && qty < instCfg.minQty()) {
            return QUANTITY_BELOW_MINIMUM;
        }

        // Step 19: Maximum quantity
        if (instCfg.maxQty() > 0 && qty > instCfg.maxQty()) {
            return QUANTITY_ABOVE_MAXIMUM;
        }

        // Step 20: Lot-size conformance
        if (instCfg.lotSize() > 0 && qty % instCfg.lotSize() != 0) {
            return "Quantity not a multiple of lot size";
        }
        String rejection = ctx.minQuantity() > 0 ? minQtyChecks(ctx, qty) : null;
        if (rejection == null && ctx.displayQuantity() > 0) {
            rejection = displayQtyChecks(ctx, instCfg);
        }
        return rejection;
    }

    /// Step 21: MinQty validation.
    private static @Nullable String minQtyChecks(final OrderContext ctx, final long qty) {
        if (ctx.minQuantity() > qty) {
            return "MinQty exceeds order quantity";
        }
        // MinQty is incompatible with order types that cannot rest:
        // Market (1) and FOK (3). IOC (2) is also incompatible — FOK
        // is full-or-nothing so MinQty is redundant; Market orders
        // execute against available qty regardless.
        int otype = ctx.orderType();
        if (otype == 1) {
            return "MinQty not permitted for market orders";
        }
        if (otype == 3) {
            return "MinQty not permitted for FOK orders";
        }
        return null;
    }

    /// Step 22: Iceberg DisplayQty.
    private static @Nullable String displayQtyChecks(final OrderContext ctx, final Instrument instCfg) {
        // Iceberg (MaxFloor) is incompatible with order types that cannot rest:
        // Market (1), IOC (2), FOK (3). Reject before reaching the matching layer.
        int orderTypeWire = ctx.orderType();
        if (orderTypeWire == 1) {
            return "MaxFloor not permitted for market orders";
        }
        if (orderTypeWire == 2) {
            return "MaxFloor not permitted for IOC orders";
        }
        if (orderTypeWire == 3) {
            return "MaxFloor not permitted for FOK orders";
        }
        if (instCfg.minDisplayQty() > 0 && ctx.displayQuantity() < instCfg.minDisplayQty()) {
            return "DisplayQty below minimum";
        }
        return null;
    }

    /// Steps 23 to 30: the notional, exposure, position, daily-volume and resting-order limits.
    private @Nullable String riskChecks(final OrderContext ctx, final Instrument instCfg, final int instrumentId,
            final int firmId, final boolean isCancelReplace) {
        // T-0289: the order's notional in currency × 10,000 on the instrument's basis
        // ([Notional]); Notional.TOO_LARGE exceeds every limit, and NO_REFERENCE is a market
        // order with nothing to count it at, refused while a notional limit applies.
        final LimitResolver resolver = limitResolver;
        String rejection = null;
        PublishedTotalsGuard guard = publishedTotals;
        long orderNotional = resolver == null && guard == null ? 0L
                : orderNotional(ctx, instCfg, instrumentId, ctx.price(), ctx.quantity());
        staleRejects = guard != null && addsExposure(ctx, instCfg, instrumentId, orderNotional, isCancelReplace)
                && guard.rejectsNow();
        replacedQuantity = -1L;
        if (resolver != null) {
            rejection = notionalLimitChecks(ctx, resolver, instrumentId, firmId, orderNotional, isCancelReplace);
        }

        // Steps 27-28: Short sell marking (SS-1) and short sale price test (SS-2)
        // Deferred to v2 (requires external price feed integration)

        // Step 29: Wash trade prevention (WT-1)
        // Deferred to v2 (requires cross-session firm order book lookup)

        return rejection == null ? restingOrderCheck(ctx, firmId, isCancelReplace) : rejection;
    }

    /// T-0584 (ADR 058, section 5): an order adds exposure if it is new, or a replace that raises the
    /// quantity or the counted value (its notional on the instrument's basis, a stop order's at its stop
    /// price, as the checks count it).
    private boolean addsExposure(final OrderContext ctx, final Instrument instCfg, final int instrumentId,
            final long orderNotional, final boolean isCancelReplace) {
        if (!isCancelReplace || replacedQuantity < 0L || ctx.quantity() > replacedQuantity) {
            return true;
        }
        long before = orderNotional(ctx, instCfg, instrumentId, replacedPrice != 0L ? replacedPrice : replacedStopPx,
                replacedQuantity);
        return orderNotional > before;
    }

    /// T-0584: the order that the next replace checked names: its quantity, price and stop price, so that
    /// the stale rule can tell whether the replace adds exposure. Called just before [#validate].
    ///
    /// @param quantity the order's quantity
    /// @param price the order's price, 0 for none
    /// @param stopPx the order's stop price, 0 for none
    public void replacing(final long quantity, final long price, final long stopPx) {
        this.replacedQuantity = quantity;
        this.replacedPrice = price;
        this.replacedStopPx = stopPx;
    }

    /// T-0584 (ADR 058): sets the copy of the other gateways' totals that the firm-wide and account
    /// checks add to their own counts. Without one, the checks count this gateway alone.
    ///
    /// @param guard the copy and its age rule, or `null` for none
    public void setPublishedTotals(final @Nullable PublishedTotalsGuard guard) {
        this.publishedTotals = guard;
    }

    /// T-0584: the rejection for a stale copy, the exposure counted so far given back.
    private String staleRejection(final OrderContext ctx, final int firmId) {
        undoExposure(ctx.orderId(), firmId);
        PublishedTotalsGuard guard = publishedTotals;
        if (guard != null) {
            guard.rejected();
        }
        return PublishedTotalsGuard.STALE_TEXT;
    }

    /// Steps 23 to 26, which apply only with a limit resolver.
    private @Nullable String notionalLimitChecks(final OrderContext ctx, final LimitResolver resolver,
            final int instrumentId, final int firmId, final long orderNotional, final boolean isCancelReplace) {
        // Step 23: Notional value cap (N-1)
        long maxOrderNotional = resolver.resolve(
                LimitType.MAX_ORDER_NOTIONAL, ctx.accountId(), 0, firmId, instrumentId);
        if (maxOrderNotional > 0) {
            if (orderNotional == NO_REFERENCE) {
                return MARKET_ORDER_NO_REFERENCE_PRICE;
            }
            if (orderNotional > maxOrderNotional) {
                return ORDER_NOTIONAL_EXCEEDED;
            }
        }
        final OpenOrderTrackers sessionTracker = openOrderTracker;
        String rejection = sessionTracker == null ? null
                : sessionExposureCheck(ctx, resolver, sessionTracker, instrumentId, firmId, orderNotional,
                        isCancelReplace);
        final FirmOpenOrderTracker firmTracker = firmOpenOrderTracker;
        if (rejection == null && firmTracker != null && firmId > 0) {
            rejection = firmExposureCheck(ctx, resolver, firmTracker, instrumentId, firmId, orderNotional);
        }
        final PositionStore positions = positionStore;
        if (rejection == null && positions != null) {
            rejection = positionCheck(ctx, resolver, positions, instrumentId, firmId);
        }
        final DailyVolumeStore dailyVolumes = dailyVolumeStore;
        if (rejection == null && dailyVolumes != null) {
            rejection = dailyVolumeCheck(ctx, resolver, dailyVolumes, instrumentId, firmId, orderNotional);
        }
        return rejection;
    }

    /// Step 24: Open exposure (N-2) — per-session.
    ///
    /// Phase B.1: tryAddOrder records the order's notional in the
    /// tracker. If the projected exposure exceeds the limit, tryAddOrder
    /// returns false and the order is rejected. The exposure is released
    /// by ExposureReleaseHandler on the response-poller thread when a
    /// terminal event (fill, cancel, reject) arrives.
    private @Nullable String sessionExposureCheck(final OrderContext ctx, final LimitResolver resolver,
            final OpenOrderTrackers tracker, final int instrumentId, final int firmId, final long orderNotional,
            final boolean isCancelReplace) {
        long maxExposure = resolver.resolve(
                LimitType.MAX_OPEN_EXPOSURE, ctx.accountId(), 0, firmId, instrumentId);
        if (maxExposure <= 0) {
            return null;
        }
        if (orderNotional == NO_REFERENCE) {
            return MARKET_ORDER_NO_REFERENCE_PRICE;
        }
        long prior = tracker.notionalOf(ctx.orderId());
        // T-0221: a cancel/replace changes the total by the difference from what
        // is tracked for the order; it is not a second order.
        // T-0260: counted against the order's own session.
        boolean accepted = isCancelReplace
                ? tracker.tryReplaceOrder(ctx.sessionId(), ctx.orderId(), orderNotional)
                : tracker.tryAddOrder(ctx.sessionId(), ctx.orderId(), orderNotional);
        if (!accepted) {
            return OPEN_EXPOSURE_EXCEEDED;
        }
        lastPriorSessionNotional = prior;
        lastSessionExposureChanged = true;
        lastSessionCounted = orderNotional;
        return null;
    }

    /// Step 24a: Firm open exposure (N-2F).
    private @Nullable String firmExposureCheck(final OrderContext ctx, final LimitResolver resolver,
            final FirmOpenOrderTracker tracker, final int instrumentId, final int firmId, final long orderNotional) {
        long maxFirmExposure = resolver.resolve(
                LimitType.MAX_FIRM_OPEN_EXPOSURE, ctx.accountId(), 0, firmId, instrumentId);
        if (maxFirmExposure <= 0) {
            return null;
        }
        if (orderNotional == NO_REFERENCE) {
            undoExposure(ctx.orderId(), firmId);
            return MARKET_ORDER_NO_REFERENCE_PRICE;
        }
        PublishedTotalsGuard guard = publishedTotals;
        if (staleRejects && guard != null && guard.firmShared(firmId)) {
            return staleRejection(ctx, firmId);
        }
        long others = guard == null ? 0L : guard.copy().firm(firmId).first();
        long prior = tracker.notionalOf(ctx.orderId());
        // T-0584: against the resolved limit; the tracker's own map knows only the firms registered when
        // it was made, which on a cluster gateway (sessions mirrored in later) is none.
        if (!tracker.tryReplaceOrder(firmId, ctx.orderId(), orderNotional, others, maxFirmExposure)) {
            // Put the per-session tracker back as step 24 found it.
            undoExposure(ctx.orderId(), firmId);
            return FIRM_OPEN_EXPOSURE_EXCEEDED;
        }
        lastPriorFirmNotional = prior;
        lastFirmExposureChanged = true;
        return null;
    }

    /// Step 25: Position limit (N-3).
    private @Nullable String positionCheck(final OrderContext ctx, final LimitResolver resolver,
            final PositionStore positions, final int instrumentId, final int firmId) {
        int accountId = ctx.accountId();
        long maxNetLong = resolver.resolve(
                LimitType.MAX_NET_LONG_POSITION, accountId, 0, firmId, instrumentId);
        long maxNetShort = resolver.resolve(
                LimitType.MAX_NET_SHORT_POSITION, accountId, 0, firmId, instrumentId);
        long maxGross = resolver.resolve(
                LimitType.MAX_GROSS_POSITION, accountId, 0, firmId, instrumentId);
        if (maxNetLong <= 0 && maxNetShort <= 0 && maxGross <= 0) {
            return null;
        }
        if (staleRejects) {
            return staleRejection(ctx, firmId);
        }
        PublishedTotalsGuard guard = publishedTotals;
        PublishedTotals.Pair others = guard == null ? PublishedTotals.Pair.ZERO
                : guard.copy().position(accountId, instrumentId);
        if (!positions.checkLimits(accountId, instrumentId, ctx.side(), ctx.quantity(), others.first(),
                others.second(), maxNetLong, maxNetShort, maxGross)) {
            // T-0221: the order is not going ahead; give back the exposure
            // steps 24 and 24a just counted for it.
            undoExposure(ctx.orderId(), firmId);
            return POSITION_LIMIT_EXCEEDED;
        }
        return null;
    }

    /// Step 26: Daily volume (N-4).
    private @Nullable String dailyVolumeCheck(final OrderContext ctx, final LimitResolver resolver,
            final DailyVolumeStore dailyVolumes, final int instrumentId, final int firmId, final long orderNotional) {
        int accountId = ctx.accountId();
        long maxDailyQty = resolver.resolve(
                LimitType.MAX_DAILY_QTY, accountId, 0, firmId, instrumentId);
        long maxDailyNotional = resolver.resolve(
                LimitType.MAX_DAILY_NOTIONAL, accountId, 0, firmId, instrumentId);
        if (maxDailyQty <= 0 && maxDailyNotional <= 0) {
            return null;
        }
        if (maxDailyNotional > 0 && orderNotional == NO_REFERENCE) {
            undoExposure(ctx.orderId(), firmId);
            return MARKET_ORDER_NO_REFERENCE_PRICE;
        }
        if (staleRejects) {
            return staleRejection(ctx, firmId);
        }
        PublishedTotalsGuard guard = publishedTotals;
        PublishedTotals.Pair others = guard == null ? PublishedTotals.Pair.ZERO
                : guard.copy().dailyVolume(accountId, instrumentId);
        // The other gateways' volume is added to the order's: the limit test is the same sum.
        if (!dailyVolumes.checkLimits(accountId, instrumentId, Notional.add(ctx.quantity(), others.first()),
                Notional.add(Math.max(0L, orderNotional), others.second()), maxDailyQty, maxDailyNotional)) {
            undoExposure(ctx.orderId(), firmId);
            return DAILY_VOLUME_EXCEEDED;
        }
        return null;
    }

    /// Step 30 (Rule R-2, T-0260): the resting-order limits, per session, per firm and for
    /// the venue. A new order is counted here; a cancel/replace is the same order.
    private @Nullable String restingOrderCheck(final OrderContext ctx, final int firmId,
            final boolean isCancelReplace) {
        final RestingOrderCounts counts = restingOrderCounts;
        if (isCancelReplace || counts == null) {
            return null;
        }
        PublishedTotalsGuard guard = publishedTotals;
        if (staleRejects && guard != null && counts.limitsFirms() && guard.firmShared(firmId)) {
            return staleRejection(ctx, firmId);
        }
        long others = guard == null ? 0L : guard.copy().firm(firmId).second();
        RestingOrderCounts.Layer refused = counts.tryAdd(ctx.orderId(), ctx.sessionId(), firmId, others);
        if (refused != null) {
            undoExposure(ctx.orderId(), firmId);
            return refused.refusal();
        }
        lastRestingCounted = firmId != 0;
        return null;
    }

    private boolean isFirmSuspended(final int firmId) {
        if (firmId == 0) {
            return false;
        }
        Firm firm = membershipService.findFirm(firmId).orElse(null);
        return firm != null && firm.suspended();
    }

    /// T-0260: sets the resting-order counts the validator checks and counts new orders in (Rule
    /// R-2). Without them no resting-order limit applies.
    ///
    /// @param countsArg the counts, or `null` for none
    public void setRestingOrderCounts(final @Nullable RestingOrderCounts countsArg) {
        this.restingOrderCounts = countsArg;
    }

    // -------------------------------------------------------------------------
    // RFQ pre-trade validation (Phase F — rules RF-1 through RF-6)
    // -------------------------------------------------------------------------

    /// Validates an inbound QuoteRequest against RFQ-specific pre-trade rules.
    ///
    /// @param instrumentId the target instrument
    /// @param sessionId integer session id of the requester
    /// @param firmId firm id of the requester
    /// @param senderCompId participant CompID
    ///
    /// @return null if all checks pass, or a rejection reason string
    public @Nullable String validateRfqQuoteRequest(final int instrumentId, final int sessionId,
            final int firmId, final String senderCompId) {
        return validateRfqQuoteRequest(instrumentId, sessionId, firmId, 0);
    }

    /// As [#validateRfqQuoteRequest(int, int, int, String)], with the kill switch also checked on the
    /// account the request names (T-0308, Feature 011 Rule RK-2).
    ///
    /// @param instrumentId the target instrument
    /// @param sessionId integer session id of the requester
    /// @param firmId firm id of the requester
    /// @param accountId the account the request names, 0 for none
    ///
    /// @return null if all checks pass, or a rejection reason string
    public @Nullable String validateRfqQuoteRequest(final int instrumentId, final int sessionId,
            final int firmId, final int accountId) {
        // RF-1: Trading mode must be RFQ or BOTH
        Instrument instCfg = instrumentService.findInstrument(instrumentId).orElse(null);
        if (instCfg != null) {
            TradingMode mode = instCfg.tradingMode();
            if (mode != TradingMode.RFQ && mode != TradingMode.BOTH) {
                return "Instrument does not support RFQ trading mode";
            }
        }

        // RF-2: Firm not suspended — looked up via MembershipService.
        if (isFirmSuspended(firmId)) {
            return "Firm suspended";
        }

        // RF-3: Kill switch not active; T-0587: nor a breach level that refuses new orders
        if (killSwitchRegistry.isBlocked(sessionId, firmId, accountId)) {
            return "Kill switch active";
        }
        String breach = breachLevels.refusesNew(firmId);
        if (breach != null) {
            return breach;
        }

        // RF-4, T-0303 (Feature 011 Rule RF-TS): RFQs follow the order book; a request is taken only
        // while the instrument is in continuous trading.
        TradingState state = sessionTradingStateCache.getState(instrumentId);
        if (state != TradingState.CONTINUOUS) {
            return "Instrument not available for RFQ: " + state;
        }

        // RF-5: Market state must be open
        if (!marketStateManager.isOpen()) {
            return "Market is not open";
        }

        // RF-6: Rate limit check (if configured)
        // Deferred — RFQ rate limiting uses the same session bucket as order
        // entry; the check is performed in PreTradeValidator.validate step 11.
        // For QuoteRequests we skip the per-message rate check since the RFQ
        // engine itself enforces the concurrent-RFQ limit (AC-RFQ-87).

        // all checks passed
        return null;
    }

    /// T-0308 (Feature 011 Rule RK-2): whether an RFQ party may quote or accept: its firm not
    /// suspended, and no kill switch on its session, firm or account.
    ///
    /// @param sessionId the party's session
    /// @param firmId its firm, 0 for none
    /// @param accountId the account it names, 0 for none
    /// @return `null` when it may, or the refusal (`Firm suspended`, `Kill switch active`)
    public @Nullable String validateRfqParty(final int sessionId, final int firmId, final int accountId) {
        if (isFirmSuspended(firmId)) {
            return "Firm suspended";
        }
        if (killSwitchRegistry.isBlocked(sessionId, firmId, accountId)) {
            return "Kill switch active";
        }
        return breachLevels.refusesNew(firmId); // T-0587 (ADR 059, section 5)
    }

    /// T-0289: the order's notional for the limits, in currency × 10,000 on the instrument's
    /// basis ([Notional]). A priced order counts at its price; a stop order without one at its
    /// stop price; a market order at its reference price ([#marketReferencePrice]), and with none,
    /// as [MarketOrderNoReference] says.
    ///
    /// @return the notional, [Notional#TOO_LARGE], or [#NO_REFERENCE] for a market order refused for
    ///         having no reference price
    private long orderNotional(final OrderContext ctx, final Instrument instCfg, final int instrumentId,
            final long price, final long qty) {
        long at = price != 0 ? price : ctx.stopPx();
        if (at == 0) {
            at = marketReferencePrice(instrumentId, ctx.side());
            if (at == 0) {
                switch (marketOrderNoReference) {
                    case ALLOW -> {
                        return 0L;
                    }
                    case MAX_PRICE -> {
                        if (instCfg.maxPrice() <= 0) {
                            return NO_REFERENCE;
                        }
                        at = instCfg.maxPrice();
                    }
                    default -> {
                        return NO_REFERENCE;
                    }
                }
            }
        }
        EffectiveConfigLookup bases = notionalBases;
        NotionalBasis basis = bases != null ? bases.notionalBasis(instrumentId) : NotionalBasis.DEFAULT;
        return basis.notional(qty, at);
    }

    /// T-0584 (ADR 058, section 1): an instrument's notional basis, from the same lookup as the
    /// notional checks and the fills' daily notional.
    ///
    /// @param instrumentId the instrument
    /// @return its basis; [NotionalBasis#DEFAULT] when no lookup is set
    public NotionalBasis notionalBasis(final int instrumentId) {
        EffectiveConfigLookup bases = notionalBases;
        return bases != null ? bases.notionalBasis(instrumentId) : NotionalBasis.DEFAULT;
    }

    /// T-0584 (ADR 058, section 1): what the firm's open-exposure tracker holds for an order, after
    /// its checks: the value a replica counts for the order's firm.
    ///
    /// @param orderId the order
    /// @return the counted value, 0 if the order is not counted (no firm-wide limit applied)
    public long firmCountedOf(final long orderId) {
        FirmOpenOrderTracker tracker = firmOpenOrderTracker;
        return tracker == null ? 0L : Math.max(0L, tracker.notionalOf(orderId));
    }

    /// T-0584 (ADR 058, section 1): whether an order is counted in its firm's resting orders, after
    /// its checks. A new order's answer is the check's own; a replace is the same order, and asks the
    /// counts.
    ///
    /// @param orderId the order
    /// @param isReplace whether the order was checked as a replace
    /// @return `true` if the resting-order counts hold it under a firm
    public boolean restingCountedOf(final long orderId, final boolean isReplace) {
        if (!isReplace) {
            return lastRestingCounted;
        }
        RestingOrderCounts counts = restingOrderCounts;
        return counts != null && counts.countedForFirm(orderId);
    }

    /// T-0482: an instrument's price basis, from the same lookup as the notional checks, so that an
    /// order's `PriceType (423)` is read as its notional is counted.
    ///
    /// @param instrumentId the instrument
    /// @return its basis; per unit when no lookup is set or no tier defines it
    public PriceBasis priceBasis(final int instrumentId) {
        EffectiveConfigLookup bases = notionalBases;
        return bases != null ? bases.notionalBasis(instrumentId).priceBasis() : PriceBasis.PER_UNIT;
    }

    /// T-0483: an instrument's contract multiplier, from the same lookup as the notional checks, so that
    /// an order's `QtyType (854)` is read as its notional is counted.
    ///
    /// @param instrumentId the instrument
    /// @return its multiplier; 1 when no lookup is set or no tier defines it
    public long contractMultiplier(final int instrumentId) {
        EffectiveConfigLookup bases = notionalBases;
        return bases != null ? bases.notionalBasis(instrumentId).multiplier() : 1L;
    }

    /// T-0289: the price a market order's notional is counted at, the highest it can fill at.
    ///
    /// - A buy: the collar's upper bound when the collar is on (its reference, the last trade or
    ///   the best ask, plus the width), otherwise the best ask, otherwise the last trade.
    /// - A sell: the best bid, otherwise the last trade. A sell fills at bids, so the collar's
    ///   lower bound would only lower the count.
    ///
    /// @param instrumentId the instrument
    /// @param side         the domain side (0 buy, 1 sell)
    /// @return the price, fixed-point × 10,000, or 0 when there is none
    long marketReferencePrice(final int instrumentId, final int side) {
        long last = Math.max(0L, lastTradePriceCache.getLastPrice(instrumentId));
        if (side == Side.BUY.wireValue()) {
            long ask = Math.max(0L, bestPriceCache.getBestAsk(instrumentId));
            MarketOrderCollar collar = marketOrderCollar;
            int width = collar.widthBps();
            if (width > 0) {
                long reference = collar.referenceIsLastTrade() && last > 0 ? last : ask;
                if (reference > 0) {
                    long band = reference > Long.MAX_VALUE / width ? Long.MAX_VALUE : reference * width / 10_000L;
                    return Notional.add(reference, band);
                }
            }
            return ask > 0 ? ask : last;
        }
        long bid = Math.max(0L, bestPriceCache.getBestBid(instrumentId));
        return bid > 0 ? bid : last;
    }

    /// T-0288: checks a price on an RFQ `Quote (35=S)` or `QuoteResponse (35=AJ)` as an order's price
    /// is checked (Feature 004 Rules P-1 to P-3): not negative, a multiple of the instrument's tick,
    /// and within its minimum and maximum price. A price of 0 is the side not quoted, and passes.
    ///
    /// @param instrumentId the RFQ's instrument
    /// @param bid          `true` for `BidPx (132)`, `false` for `OfferPx (133)`
    /// @param price        the price, fixed-point x10,000
    /// @return `null` if the price passes, or the rejection reason
    public @Nullable String validateRfqPrice(final int instrumentId, final boolean bid, final long price) {
        String field = bid ? "BidPx" : "OfferPx";
        if (price < 0) {
            return field + " must not be negative";
        }
        if (price == 0) {
            return null;
        }
        Instrument instCfg = instrumentService.findInstrument(instrumentId).orElse(null);
        return instCfg == null ? null : rfqPriceBounds(instCfg, bid, field, price);
    }

    /// [#validateRfqPrice]'s checks against the instrument: its tick, minimum and maximum price.
    private static @Nullable String rfqPriceBounds(final Instrument instCfg, final boolean bid, final String field,
            final long price) {
        if (instCfg.tickSize() > 0 && price % instCfg.tickSize() != 0) {
            return field + " not a multiple of tick size";
        }
        if (instCfg.minPrice() > 0 && price < instCfg.minPrice()) {
            return bid ? BID_PX_BELOW_MINIMUM : OFFER_PX_BELOW_MINIMUM;
        }
        if (instCfg.maxPrice() > 0 && price > instCfg.maxPrice()) {
            return bid ? BID_PX_ABOVE_MAXIMUM : OFFER_PX_ABOVE_MAXIMUM;
        }
        return null;
    }

    // --- private helpers ---

    /// Feature 035: post-translation OrdType/TIF coherence check
    /// (rules T1-3a, T1-3b). Returns the rejection text on failure, or
    /// `null` if the order is coherent. The implicit FIX rejection
    /// reason for every failure is `OrdRejReason=11
    /// (UnsupportedOrderCharacteristic)`.
    ///
    /// Rules:
    ///
    /// - Internal `OrderType.MOO` requires `TimeInForce.OPG`
    /// - Internal `OrderType.LOO` requires `TimeInForce.OPG`
    /// - Internal `OrderType.MOC` requires `TimeInForce.CLO`
    /// - Internal `OrderType.LOC` requires `TimeInForce.CLO`
    /// - `MOO`/`MOC` reject when `price != 0` ("must carry no price")
    /// - `LOO`/`LOC` reject when `price == 0` ("must carry a price")
    ///
    /// The FIXTranslator already handles the wire-form coherence
    /// (legacy `OrdType=M/C` paired against unsupported TIFs); this
    /// method handles the post-translation internal coherence so
    /// that fabricated OrderContexts (e.g. via
    /// `OrderCancelReplaceRequest` field substitution) cannot bypass
    /// the rule.
    ///
    /// @param orderType the internal `OrderType` wire value
    /// @param timeInForce the FIX `TimeInForce` wire value
    /// @param price the limit price (fixed-point x 10,000); 0 if absent
    /// @return rejection text, or `null` if coherent
    @Nullable
    String validateAuctionTifOrdTypeCoherence(final int orderType, final int timeInForce, final long price) {
        if (orderType == OrderType.MOO.wireValue()) {
            return auctionCoherence(timeInForce, TimeInForce.OPG, price == 0L, "MOO requires no Price");
        }
        if (orderType == OrderType.LOO.wireValue()) {
            return auctionCoherence(timeInForce, TimeInForce.OPG, price != 0L, "LOO requires Price");
        }
        if (orderType == OrderType.MOC.wireValue()) {
            return auctionCoherence(timeInForce, TimeInForce.CLO, price == 0L, "MOC requires no Price");
        }
        if (orderType == OrderType.LOC.wireValue()) {
            return auctionCoherence(timeInForce, TimeInForce.CLO, price != 0L, "LOC requires Price");
        }
        // Inverse coherence: by this point, orderType is not MOO/LOO/MOC/LOC
        // (those each returned above), so an OPG / CLO TIF here is always
        // paired with a non-auction OrderType.
        if (timeInForce == TimeInForce.OPG.wireValue()
                || timeInForce == TimeInForce.CLO.wireValue()) {
            return INCOHERENT_ORD_TYPE_TIF;
        }
        return null;
    }

    /// An auction-only order type's coherence: its own TIF, and a price only if it is a limit type.
    private static @Nullable String auctionCoherence(final int timeInForce, final TimeInForce required,
            final boolean priceCoherent, final String priceRejection) {
        if (timeInForce != required.wireValue()) {
            return INCOHERENT_ORD_TYPE_TIF;
        }
        return priceCoherent ? null : priceRejection;
    }

    /// Feature 035: phase-acceptance gate for auction-only order types
    /// (MOO/LOO/MOC/LOC). Under [EntryPolicy#STAGED] this method is a
    /// no-op (matching layer performs routing/holding via
    /// `AuctionPendingQueue`). Under [EntryPolicy#STRICT]:
    ///
    /// - `MOO`/`LOO` are accepted only when state is
    ///   `TradingState.PRE_OPEN`, OR state is
    ///   `TradingState.OPENING_AUCTION` AND sub-phase is
    ///   `AuctionSubPhase.COLLECTING`
    /// - `MOC`/`LOC` are accepted only when state is
    ///   `TradingState.PRE_CLOSE`, OR state is
    ///   `TradingState.CLOSING_AUCTION` AND sub-phase is
    ///   `AuctionSubPhase.COLLECTING`
    ///
    /// Other order types pass through this gate unchanged.
    ///
    /// The implicit FIX rejection reason on failure is
    /// `OrdRejReason=4 (TooLateToEnter)`.
    ///
    /// @param orderType the internal `OrderType` wire value
    /// @param instrumentId the instrument identifier
    /// @param policy the venue auction-entry policy
    /// @return rejection text, or `null` if accepted
    @Nullable
    String validateAuctionPhaseAcceptance(final int orderType, final int instrumentId, final EntryPolicy policy) {
        if (policy == EntryPolicy.STAGED) {
            return null;
        }
        boolean isOpening = orderType == OrderType.MOO.wireValue()
                || orderType == OrderType.LOO.wireValue();
        boolean isClosing = orderType == OrderType.MOC.wireValue()
                || orderType == OrderType.LOC.wireValue();
        if (!isOpening && !isClosing) {
            return null;
        }
        SessionTradingStateCache.PhaseSnapshot snapshot =
                sessionTradingStateCache.snapshot(instrumentId);
        TradingState state = snapshot.state();
        AuctionSubPhase subPhase = snapshot.subPhase();
        boolean accept;
        if (isOpening) {
            accept = state == TradingState.PRE_OPEN
                    || (state == TradingState.OPENING_AUCTION
                            && subPhase == AuctionSubPhase.COLLECTING);
        } else {
            accept = state == TradingState.PRE_CLOSE
                    || (state == TradingState.CLOSING_AUCTION
                            && subPhase == AuctionSubPhase.COLLECTING);
        }
        if (!accept) {
            // FIX 4.4 OrdRejReason=4 (TooLateToEnter)
            return "Auction TIF not valid in current trading phase";
        }
        return null;
    }

    /// Wire-value helper for [OrderType#requiresParticipantPrice]:
    /// converts the int wire value to the enum, or returns the legacy
    /// `requires-price` stance (Limit/IOC/FOK/StopLimit) for unknown
    /// wire values to preserve existing behaviour. Used by F-004
    /// rules P-1/P-2/P-3 applicability after the Feature 035
    /// extension.
    private static boolean requiresParticipantPriceForWire(final int wireValue) {
        for (final OrderType ot : ORDER_TYPES) {
            if (ot.wireValue() == wireValue) {
                return ot.requiresParticipantPrice();
            }
        }
        // Unknown wire value: the legacy hard-coded requires-price stance (Limit/IOC/FOK/StopLimit,
        // wire values 0, 2, 3 and 5) names only known values, so an unknown one never requires it.
        return false;
    }

    private boolean isTifSupported(final int tif) {
        // 0=Day, 1=GTC, 2=OPG (Feature 035), 3=IOC, 4=FOK,
        // 5=CLO (Feature 035), 6=GTD are supported
        return tif == TimeInForce.DAY.wireValue()
                || tif == TimeInForce.GTC.wireValue()
                || tif == TimeInForce.OPG.wireValue()
                || tif == TimeInForce.IOC.wireValue()
                || tif == TimeInForce.FOK.wireValue()
                || tif == TimeInForce.CLO.wireValue()
                || tif == TimeInForce.GTD.wireValue();
    }

    private boolean isModeAllowingOrderEntry(final Instrument cfg) {
        // ORDER and BOTH modes allow order entry; RFQ-only mode does not
        TradingMode mode = cfg.tradingMode();
        return mode == TradingMode.ORDER
                || mode == TradingMode.BOTH;
    }

    private @Nullable String checkPriceBand(
            final Instrument instCfg, final int side, final long price) {
        int instrumentId = instCfg.id();
        long referencePrice;

        if ("BEST_OPPOSITE".equals(instCfg.priceBandReference())) {
            // side 0=Buy uses bestAsk; side 1=Sell uses bestBid
            if (side == 0) {
                referencePrice = bestPriceCache.getBestAsk(instrumentId);
            } else {
                referencePrice = bestPriceCache.getBestBid(instrumentId);
            }
        } else {
            // LAST_TRADE
            referencePrice = lastTradePriceCache.getForPriceBand(instrumentId);
        }

        if (referencePrice <= 0) {
            // No reference price available — skip band check
            return null;
        }

        int bps = instCfg.priceBandWidthBps();
        // T-0290: bounded like the collar, so a large price cannot overflow (ADR 046 §2).
        long bandWidth = bps > 0 && referencePrice > Long.MAX_VALUE / bps
                ? Long.MAX_VALUE / 2 : referencePrice * bps / 10_000L;
        long lower = referencePrice - bandWidth;
        long upper = referencePrice + bandWidth;

        if (price < lower || price > upper) {
            return PRICE_OUTSIDE_BAND;
        }
        return null;
    }

    /// T-0264: whether a refusal from [#validate] is for an order that exceeds a limit
    /// (`RejectCause.EXCEEDS_LIMIT`): the price bounds and band, the quantity bounds, the notional,
    /// position and daily-volume limits, and the limits on open orders. The rate limits are not
    /// among them (Rules R-1, R-1F: `OrdRejReason=0`).
    ///
    /// @param text the refusal's text
    /// @return `true` for a limit refusal
    static boolean exceedsLimit(final String text) {
        return EXCEEDS_LIMIT.contains(text) || text.startsWith(RestingOrderCounts.REFUSAL_PREFIX);
    }
}
