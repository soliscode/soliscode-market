/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.IntUnaryOperator;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Notional;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.RfqRiskCheck;

/// T-0308 (Feature 011 Rule RK, RQ-8): the venue's [RfqRiskCheck]. Both sides of an RFQ trade meet the
/// limits an order meets ([PreTradeValidator#validate] steps 23, 25 and 26), resolved for each side's
/// account as [LimitResolver] resolves them for an order, on the instrument's notional basis (T-0289),
/// with the RFQ trades not yet counted in the stores added ([RfqTradesInFlight]). The kill switch and
/// suspension come first, the requester's side before the dealer's.
///
/// The texts are the order's, so the session layer gives a refusal the order's OrdRejReason
/// ([ValidationCauses#infer]).
///
/// Thread safety: [#check], [#refusal], [#dealerBlocked] and [#executing] on the RFQ engine thread;
/// [#settled] on the RFQ response poller's. The stores, the limits and the kill switch are read safely
/// from any thread.
public final class RfqPreTradeRisk implements RfqRiskCheck {

    /// The id of no session, for a dealer whose session is not found.
    public static final int NO_SESSION = 0;

    private final KillSwitchRegistry killSwitch;
    private final MembershipService membership;
    private final @Nullable LimitResolver limits;
    private final PositionStore positions;
    private final DailyVolumeStore dailyVolume;
    private final RfqTradesInFlight inFlight;
    private final IntUnaryOperator dealerFirm;
    private final IntUnaryOperator dealerSession;
    private volatile @Nullable EffectiveConfigLookup notionalBases;

    private final RfqTradesInFlight.Sums sums = new RfqTradesInFlight.Sums();
    private String refusal = "";
    /// Run between the in-flight read and the store reads; a test sets it to settle a trade there.
    private Runnable betweenReads = () -> { };

    /// Creates the check.
    ///
    /// @param killSwitchArg the kill switch
    /// @param membershipArg the firms, for suspension
    /// @param limitsArg the limits; `null` when the venue has none (only the kill switch and suspension apply)
    /// @param positionsArg the positions
    /// @param dailyVolumeArg the daily volume
    /// @param inFlightArg the RFQ trades not yet counted in the stores
    /// @param dealerFirmArg a dealer's firm from its dealer id (0 for none)
    /// @param dealerSessionArg a dealer's session id from its dealer id ([#NO_SESSION] when not found)
    public RfqPreTradeRisk(final KillSwitchRegistry killSwitchArg, final MembershipService membershipArg,
                           final @Nullable LimitResolver limitsArg, final PositionStore positionsArg,
                           final DailyVolumeStore dailyVolumeArg, final RfqTradesInFlight inFlightArg,
                           final IntUnaryOperator dealerFirmArg, final IntUnaryOperator dealerSessionArg) {
        this.killSwitch = killSwitchArg;
        this.membership = membershipArg;
        this.limits = limitsArg;
        this.positions = positionsArg;
        this.dailyVolume = dailyVolumeArg;
        this.inFlight = inFlightArg;
        this.dealerFirm = dealerFirmArg;
        this.dealerSession = dealerSessionArg;
    }

    /// Sets each instrument's notional basis; without it every instrument counts per unit, × 1.
    ///
    /// @param lookup the lookup
    public void setNotionalBasisLookup(final EffectiveConfigLookup lookup) {
        this.notionalBases = lookup;
    }

    @Override
    public int check(final int instrumentId, final int requesterId, final int requesterFirmId,
                     final int requesterAccountId, final int requesterSide, final int dealerId,
                     final int dealerAccountId, final long price, final long quantity) {
        // The requester's side first, whether it can trade and then its limits, so that it is told of
        // its own refusal before anything of the dealer's.
        String blocked = blocked(requesterId, requesterFirmId, requesterAccountId);
        if (blocked != null) {
            refusal = blocked;
            return REQUESTER_BLOCKED;
        }
        long notional = notional(instrumentId, price, quantity);
        String limit = limit(requesterAccountId, requesterFirmId, instrumentId, requesterSide, quantity, notional);
        if (limit != null) {
            refusal = limit;
            return REQUESTER_LIMIT;
        }
        if (dealerBlocked(dealerId, dealerAccountId)) {
            refusal = DEALER_BLOCKED_TEXT;
            return DEALER_BLOCKED;
        }
        if (limit(dealerAccountId, dealerFirm.applyAsInt(dealerId), instrumentId, requesterSide == 0 ? 1 : 0,
                quantity, notional) != null) {
            refusal = DEALER_LIMIT_TEXT;
            return DEALER_LIMIT;
        }
        refusal = "";
        return PASS;
    }

    @Override
    public String refusal() {
        return refusal;
    }

    @Override
    public boolean dealerBlocked(final int dealerId, final int dealerAccountId) {
        return blocked(dealerSession.applyAsInt(dealerId), dealerFirm.applyAsInt(dealerId), dealerAccountId) != null;
    }

    @Override
    public void executing(final long tradeId, final int instrumentId, final int requesterAccountId,
                          final int requesterSide, final int dealerAccountId, final long price,
                          final long quantity) {
        inFlight.add(tradeId, instrumentId, requesterAccountId, requesterSide, dealerAccountId, quantity,
                notional(instrumentId, price, quantity));
    }

    /// The trade has been counted in positions and daily volume ([RfqTradeDownstream]).
    ///
    /// @param tradeId the trade's id
    public void settled(final long tradeId) {
        inFlight.settle(tradeId);
    }

    /// For a test: what runs between the in-flight read and the store reads, to settle a trade there.
    ///
    /// @param hook the hook
    void betweenReads(final Runnable hook) {
        this.betweenReads = hook;
    }

    /// Why a party can't trade, or `null`.
    private @Nullable String blocked(final int sessionId, final int firmId, final int accountId) {
        if (firmId != 0) {
            Firm firm = membership.findFirm(firmId).orElse(null);
            if (firm != null && firm.suspended()) {
                return "Firm suspended";
            }
        }
        if (killSwitch.isBlocked(sessionId, firmId, accountId)) {
            return "Kill switch active";
        }
        return null;
    }

    /// The limit one side's leg of the trade breaks, or `null`. The in-flight sums are read before the
    /// stores ([RfqTradesInFlight]).
    private @Nullable String limit(final int accountId, final int firmId, final int instrumentId, final int side,
                                   final long quantity, final long notional) {
        LimitResolver resolver = limits;
        if (resolver == null) {
            return null;
        }
        long maxNotional = resolver.resolve(LimitType.MAX_ORDER_NOTIONAL, accountId, 0, firmId, instrumentId);
        if (maxNotional > 0 && notional > maxNotional) {
            return PreTradeValidator.ORDER_NOTIONAL_EXCEEDED;
        }
        long maxNetLong = resolver.resolve(LimitType.MAX_NET_LONG_POSITION, accountId, 0, firmId, instrumentId);
        long maxNetShort = resolver.resolve(LimitType.MAX_NET_SHORT_POSITION, accountId, 0, firmId, instrumentId);
        long maxGross = resolver.resolve(LimitType.MAX_GROSS_POSITION, accountId, 0, firmId, instrumentId);
        long maxDailyQty = resolver.resolve(LimitType.MAX_DAILY_QTY, accountId, 0, firmId, instrumentId);
        long maxDailyNotional = resolver.resolve(LimitType.MAX_DAILY_NOTIONAL, accountId, 0, firmId, instrumentId);
        boolean positionLimit = maxNetLong > 0 || maxNetShort > 0 || maxGross > 0;
        boolean dailyLimit = maxDailyQty > 0 || maxDailyNotional > 0;
        if (!positionLimit && !dailyLimit) {
            return null;
        }
        inFlight.read(accountId, instrumentId, sums);
        betweenReads.run();
        if (positionLimit && !positions.checkLimits(accountId, instrumentId, side, quantity, sums.longQty(),
                sums.shortQty(), maxNetLong, maxNetShort, maxGross)) {
            return PreTradeValidator.POSITION_LIMIT_EXCEEDED;
        }
        if (dailyLimit && !dailyVolume.checkLimits(accountId, instrumentId, Notional.add(quantity, sums.quantity()),
                Notional.add(notional, sums.notional()), maxDailyQty, maxDailyNotional)) {
            return PreTradeValidator.DAILY_VOLUME_EXCEEDED;
        }
        return null;
    }

    private long notional(final int instrumentId, final long price, final long quantity) {
        EffectiveConfigLookup bases = notionalBases;
        NotionalBasis basis = bases != null ? bases.notionalBasis(instrumentId) : NotionalBasis.DEFAULT;
        return basis.notional(quantity, price);
    }
}
