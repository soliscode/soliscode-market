/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;

/// Reusable, mutable [OeMassCancelReportView] the platform fills when it answers a mass cancel
/// request (Feature 042 design §4.2).
///
/// Thread safety: not thread-safe; one instance per sending thread.
public final class MutableOeMassCancelReportView implements OeMassCancelReportView {

    private static final String NONE = "NONE";

    private CharSequence massActionReportId = "";
    private CharSequence clOrdId = NONE;
    private char massCancelRequestType;
    private char massCancelResponse;
    private boolean hasRejectReason;
    private CharSequence rejectReason = "";
    private boolean hasTotalAffected;
    private int totalAffected;
    private boolean hasSymbol;
    private CharSequence symbol = "";
    private boolean hasText;
    private CharSequence text = "";
    private long transactTimeMillis;

    /// Creates an empty view.
    public MutableOeMassCancelReportView() {
    }

    /// Fills the view with an accepted request's report.
    ///
    /// @param clOrdIdArg the request's client order id
    /// @param requestType the request's `MassCancelRequestType`, also its `MassCancelResponse`
    /// @param totalAffectedArg the orders it affects
    /// @param symbolArg the security it is for, or `null`
    /// @param textArg a note, or `null`
    /// @param transactTimeMillisArg the venue clock's time
    /// @return this view
    public MutableOeMassCancelReportView accepted(final CharSequence clOrdIdArg, final char requestType,
            final int totalAffectedArg, final @Nullable CharSequence symbolArg, final @Nullable CharSequence textArg,
            final long transactTimeMillisArg) {
        fill(clOrdIdArg, requestType, requestType, symbolArg, textArg, transactTimeMillisArg);
        this.hasRejectReason = false;
        this.rejectReason = "";
        this.hasTotalAffected = true;
        this.totalAffected = totalAffectedArg;
        return this;
    }

    /// Fills the view with a rejected request's report (`MassCancelResponse` `0`).
    ///
    /// @param clOrdIdArg the request's client order id, or `null` (reported as `NONE`)
    /// @param requestType the request's `MassCancelRequestType`
    /// @param rejectReasonArg the `MassCancelRejectReason`
    /// @param textArg the reject text, or `null`
    /// @param transactTimeMillisArg the venue clock's time
    /// @return this view
    public MutableOeMassCancelReportView rejected(final @Nullable CharSequence clOrdIdArg, final char requestType,
            final CharSequence rejectReasonArg, final @Nullable CharSequence textArg,
            final long transactTimeMillisArg) {
        fill(clOrdIdArg != null ? clOrdIdArg : NONE, requestType, '0', null, textArg, transactTimeMillisArg);
        this.hasRejectReason = true;
        this.rejectReason = rejectReasonArg;
        this.hasTotalAffected = false;
        this.totalAffected = 0;
        return this;
    }

    private void fill(final CharSequence clOrdIdArg, final char requestType, final char response,
            final @Nullable CharSequence symbolArg, final @Nullable CharSequence textArg,
            final long transactTimeMillisArg) {
        this.clOrdId = clOrdIdArg;
        this.massCancelRequestType = requestType;
        this.massCancelResponse = response;
        this.hasSymbol = symbolArg != null;
        this.symbol = symbolArg != null ? symbolArg : "";
        this.hasText = textArg != null;
        this.text = textArg != null ? textArg : "";
        this.transactTimeMillis = transactTimeMillisArg;
    }

    @Override
    public CharSequence orderId() {
        return NONE;
    }

    @Override
    public CharSequence clOrdId() {
        return clOrdId;
    }

    @Override
    public char massCancelRequestType() {
        return massCancelRequestType;
    }

    @Override
    public char massCancelResponse() {
        return massCancelResponse;
    }

    @Override
    public boolean hasMassCancelRejectReason() {
        return hasRejectReason;
    }

    @Override
    public CharSequence massCancelRejectReason() {
        return rejectReason;
    }

    @Override
    public boolean hasTotalAffectedOrders() {
        return hasTotalAffected;
    }

    @Override
    public int totalAffectedOrders() {
        return totalAffected;
    }

    @Override
    public boolean hasSymbol() {
        return hasSymbol;
    }

    @Override
    public CharSequence symbol() {
        return symbol;
    }

    @Override
    public boolean hasText() {
        return hasText;
    }

    @Override
    public CharSequence text() {
        return text;
    }

    @Override
    public long transactTimeMillis() {
        return transactTimeMillis;
    }

    /// Sets the report's id.
    ///
    /// @param massActionReportIdArg the id, this report's alone
    /// @return this
    public MutableOeMassCancelReportView massActionReportId(final CharSequence massActionReportIdArg) {
        this.massActionReportId = massActionReportIdArg;
        return this;
    }

    @Override
    public CharSequence massActionReportId() {
        return massActionReportId;
    }
}
