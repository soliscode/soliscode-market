/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;


import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Notional;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqRiskCheck;

/// T-0308 (Feature 011 Rule RK, RQ-8), ADR 065 (T-0310, section 6): the risk check of an RFQ trade, made by
/// the requester's gateway when the RFQ engine asks ([com.soliscode.market.api.RfqEvent#RISK_CHECK]): the RFQ
/// response poller checks both legs here and answers with a `RISK_ANSWER` command. Both sides meet the
/// limits an order meets ([PreTradeValidator#validate] steps 23, 25 and 26), resolved for each side's
/// account as [LimitResolver] resolves them for an order, on the instrument's notional basis (T-0289), with
/// the RFQ trades not yet counted in the stores added ([RfqTradesInFlight], keyed by check id). The kill
/// switch and suspension come first, the requester's side before the dealer's; a dealer that cannot trade
/// is refused with the scope the block names ([#blockedScopeKind]).
///
/// The texts are the order's, so the session layer gives a refusal the order's OrdRejReason
/// ([ValidationCauses#infer]).
///
/// Thread safety: [#check], [#refusal], [#blockedScopeKind], [#blockedScopeId], [#executing] and [#settled]
/// on the RFQ response poller's thread. The stores, the limits and the kill switch are read safely from any
/// thread.
public final class RfqPreTradeRisk {

    /// The id of no session, for a party whose session is not found.
    public static final int NO_SESSION = 0;

    private final KillSwitchRegistry killSwitch;
    private final MembershipService membership;
    private final @Nullable LimitResolver limits;
    private final PositionStore positions;
    private final DailyVolumeStore dailyVolume;
    private final RfqTradesInFlight inFlight;
    private volatile @Nullable EffectiveConfigLookup notionalBases;

    private final RfqTradesInFlight.Sums sums = new RfqTradesInFlight.Sums();
    private String refusal = "";
    private int scopeKind = RfqCommand.BLOCKED_SCOPE_NONE;
    private int scopeId;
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
    public RfqPreTradeRisk(final KillSwitchRegistry killSwitchArg, final MembershipService membershipArg,
                           final @Nullable LimitResolver limitsArg, final PositionStore positionsArg,
                           final DailyVolumeStore dailyVolumeArg, final RfqTradesInFlight inFlightArg) {
        this.killSwitch = killSwitchArg;
        this.membership = membershipArg;
        this.limits = limitsArg;
        this.positions = positionsArg;
        this.dailyVolume = dailyVolumeArg;
        this.inFlight = inFlightArg;
    }

    /// Sets each instrument's notional basis; without it every instrument counts per unit, × 1.
    ///
    /// @param lookup the lookup
    public void setNotionalBasisLookup(final EffectiveConfigLookup lookup) {
        this.notionalBases = lookup;
    }

    /// Checks a trade, the requester's side first: whether it can trade and its limits, then the dealer's.
    ///
    /// @param instrumentId the instrument
    /// @param requesterSession the requester's session id, [#NO_SESSION] when it has none
    /// @param requesterFirmId the requester's firm, 0 for none
    /// @param requesterAccountId the account its QuoteRequest named, 0 for none
    /// @param requesterSide the side the requester takes (0 buy, 1 sell); the dealer takes the other
    /// @param dealerSession the dealer's session id, [#NO_SESSION] when it has none
    /// @param dealerFirmId the dealer's firm, 0 for none
    /// @param dealerAccountId the account the dealer's quote named, 0 for none
    /// @param price the execution price, fixed-point
    /// @param quantity the execution quantity
    /// @return [RfqCommand#RISK_PASS], or the kind of refusal (an [RfqCommand] `RISK_` code)
    public int check(final int instrumentId, final int requesterSession, final int requesterFirmId,
                     final int requesterAccountId, final int requesterSide, final int dealerSession,
                     final int dealerFirmId, final int dealerAccountId, final long price, final long quantity) {
        int verdict = checkRequester(instrumentId, requesterSession, requesterFirmId, requesterAccountId,
                requesterSide, price, quantity);
        return verdict != RfqCommand.RISK_PASS ? verdict
                : checkDealer(instrumentId, dealerSession, dealerFirmId, dealerAccountId, requesterSide, price,
                        quantity);
    }

    /// T-0614 (ADR 066, section 5): the requester's leg alone, as [#check] checks it first: whether it can trade,
    /// then its limits. A gateway answers the legs of its own participants.
    ///
    /// @param instrumentId the instrument
    /// @param requesterSession the requester's session id, [#NO_SESSION] when it has none
    /// @param requesterFirmId the requester's firm, 0 for none
    /// @param requesterAccountId the account its QuoteRequest named, 0 for none
    /// @param requesterSide the side the requester takes (0 buy, 1 sell)
    /// @param price the execution price, fixed-point
    /// @param quantity the execution quantity
    /// @return [RfqCommand#RISK_PASS], [RfqCommand#RISK_REQUESTER_BLOCKED] or [RfqCommand#RISK_REQUESTER_LIMIT]
    public int checkRequester(final int instrumentId, final int requesterSession, final int requesterFirmId,
                              final int requesterAccountId, final int requesterSide, final long price,
                              final long quantity) {
        scopeKind = RfqCommand.BLOCKED_SCOPE_NONE;
        scopeId = 0;
        // Whether it can trade and then its limits, so that it is told of its own refusal before anything of
        // the dealer's.
        String blocked = blocked(requesterSession, requesterFirmId, requesterAccountId);
        if (blocked != null) {
            refusal = blocked;
            return RfqCommand.RISK_REQUESTER_BLOCKED;
        }
        String limit = limit(requesterAccountId, requesterFirmId, instrumentId, requesterSide, quantity,
                notional(instrumentId, price, quantity));
        if (limit != null) {
            refusal = limit;
            return RfqCommand.RISK_REQUESTER_LIMIT;
        }
        refusal = "";
        return RfqCommand.RISK_PASS;
    }

    /// T-0614 (ADR 066, section 5): the dealer's leg alone, as [#check] checks it after the requester's.
    ///
    /// @param instrumentId the instrument
    /// @param dealerSession the dealer's session id, [#NO_SESSION] when it has none
    /// @param dealerFirmId the dealer's firm, 0 for none
    /// @param dealerAccountId the account the dealer's quote named, 0 for none
    /// @param requesterSide the side the requester takes (0 buy, 1 sell); the dealer takes the other
    /// @param price the execution price, fixed-point
    /// @param quantity the execution quantity
    /// @return [RfqCommand#RISK_PASS], [RfqCommand#RISK_DEALER_BLOCKED] or [RfqCommand#RISK_DEALER_LIMIT]
    public int checkDealer(final int instrumentId, final int dealerSession, final int dealerFirmId,
                           final int dealerAccountId, final int requesterSide, final long price,
                           final long quantity) {
        scopeKind = RfqCommand.BLOCKED_SCOPE_NONE;
        scopeId = 0;
        if (dealerBlocked(dealerSession, dealerFirmId, dealerAccountId)) {
            refusal = RfqRiskCheck.DEALER_BLOCKED_TEXT;
            return RfqCommand.RISK_DEALER_BLOCKED;
        }
        if (limit(dealerAccountId, dealerFirmId, instrumentId, requesterSide == 0 ? 1 : 0, quantity,
                notional(instrumentId, price, quantity)) != null) {
            refusal = RfqRiskCheck.DEALER_LIMIT_TEXT;
            return RfqCommand.RISK_DEALER_LIMIT;
        }
        refusal = "";
        return RfqCommand.RISK_PASS;
    }

    /// The text of the last refusal [#check] returned.
    ///
    /// @return the text for the requester
    public String refusal() {
        return refusal;
    }

    /// ADR 065 (Rule RK-5): on the last [RfqCommand#RISK_DEALER_BLOCKED], what blocks the dealer, as the
    /// block names it: [RfqCommand#BLOCKED_SCOPE_FIRM] (its firm suspended or killed),
    /// [RfqCommand#BLOCKED_SCOPE_PARTICIPANT] (its session killed) or [RfqCommand#BLOCKED_SCOPE_ACCOUNT];
    /// [RfqCommand#BLOCKED_SCOPE_NONE] otherwise.
    ///
    /// @return the scope's kind
    public int blockedScopeKind() {
        return scopeKind;
    }

    /// The blocked scope's id: the firm or the account; 0 for a session (the caller names its participant).
    ///
    /// @return the id
    public int blockedScopeId() {
        return scopeId;
    }

    /// Whether a dealer can no longer trade (its firm suspended, or a kill switch on its session, firm or
    /// account), its scope kept for [#blockedScopeKind].
    private boolean dealerBlocked(final int sessionId, final int firmId, final int accountId) {
        if (firmId != 0) {
            Firm firm = membership.findFirm(firmId).orElse(null);
            if ((firm != null && firm.suspended()) || killSwitch.isFirmBlocked(firmId)) {
                return blockedBy(RfqCommand.BLOCKED_SCOPE_FIRM, firmId);
            }
        }
        if (sessionId != NO_SESSION && killSwitch.isSessionBlocked(sessionId)) {
            return blockedBy(RfqCommand.BLOCKED_SCOPE_PARTICIPANT, 0);
        }
        if (accountId != 0 && killSwitch.isAccountBlocked(accountId)) {
            return blockedBy(RfqCommand.BLOCKED_SCOPE_ACCOUNT, accountId);
        }
        return false;
    }

    private boolean blockedBy(final int kind, final int id) {
        scopeKind = kind;
        scopeId = id;
        return true;
    }

    /// ADR 065: a trade the engine asked about has passed: it counts toward later checks, under its check
    /// id, until the engine's `RISK_RESOLVED` for the check ([#settled]).
    ///
    /// @param checkId the check's id
    /// @param instrumentId the instrument
    /// @param requesterAccountId the requester's account, 0 for none
    /// @param requesterSide the side the requester takes (0 buy, 1 sell)
    /// @param dealerAccountId the dealer's account, 0 for none
    /// @param price the execution price, fixed-point
    /// @param quantity the execution quantity
    public void executing(final long checkId, final int instrumentId, final int requesterAccountId,
                          final int requesterSide, final int dealerAccountId, final long price,
                          final long quantity) {
        inFlight.add(checkId, instrumentId, requesterAccountId, requesterSide, dealerAccountId, quantity,
                notional(instrumentId, price, quantity));
    }

    /// ADR 065: the check has been resolved (`RISK_RESOLVED`, whatever its outcome); after a trade it follows
    /// both legs, which the poller has counted in positions and daily volume by then.
    ///
    /// @param checkId the check's id
    public void settled(final long checkId) {
        inFlight.settle(checkId);
    }

    /// How many trades are in flight; for tests.
    ///
    /// @return the count
    int inFlight() {
        return inFlight.size();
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
