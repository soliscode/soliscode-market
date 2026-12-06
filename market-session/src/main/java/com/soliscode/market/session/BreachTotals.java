/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.PublishedTotals;

/// T-0587 (ADR 059, section 2) — a firm's totals and limits as the decider reads them: the sums
/// that N-2F and R-2's firm layer check, the gateway's own count plus the copy's other producers'
/// shares, and the limits as they resolve them now (Rule CFG-2, with CFG-3's runtime changes).
///
/// Thread safety: read by the decider's thread; the copy is set once by the totals' start.
public final class BreachTotals implements BreachDecider.Totals {

    private final FirmOpenOrderTracker exposure;
    private final RestingOrderCounts resting;
    private final LimitResolver limits;
    private volatile PublishedTotals others = PublishedTotals.NONE;

    /// Creates the totals.
    ///
    /// @param exposureArg the firms' open exposure on this gateway (N-2F)
    /// @param restingArg the resting-order counts on this gateway (R-2)
    /// @param limitsArg the limits' resolver
    public BreachTotals(final FirmOpenOrderTracker exposureArg, final RestingOrderCounts restingArg,
            final LimitResolver limitsArg) {
        this.exposure = exposureArg;
        this.resting = restingArg;
        this.limits = limitsArg;
    }

    /// Sets the copy of the other gateways' published totals (ADR 058), with several gateways.
    ///
    /// @param copy the copy
    public void setOthers(final PublishedTotals copy) {
        this.others = copy;
    }

    @Override
    public long total(final int firm, final BreachLimit limit) {
        PublishedTotals.Pair shares = others.firm(firm);
        return limit == BreachLimit.FIRM_OPEN_EXPOSURE ? exposure.exposureOf(firm) + shares.first()
                : resting.countOfFirm(firm) + shares.second();
    }

    @Override
    public long limit(final int firm, final BreachLimit limit) {
        return limit == BreachLimit.FIRM_OPEN_EXPOSURE
                ? limits.resolve(LimitType.MAX_FIRM_OPEN_EXPOSURE, 0, 0, firm, 0)
                : resting.firmLimit();
    }
}
