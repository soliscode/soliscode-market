/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;

/// Reusable, mutable [OeCancelRejectView] the platform fills when it rejects a cancel or
/// cancel/replace request (F-040 / ADR-036).
///
/// Thread safety: not thread-safe; one instance per sending thread.
public final class MutableOeCancelRejectView implements OeCancelRejectView {

    private CharSequence orderId = "";
    private boolean hasClOrdId;
    private CharSequence clOrdId = "";
    private boolean hasOrigClOrdId;
    private CharSequence origClOrdId = "";
    private OeOrdStatus ordStatus = OeOrdStatus.REJECTED;
    private boolean responseToCancel;
    private int cancelRejectReason;
    private boolean hasText;
    private CharSequence text = "";

    /// Creates an empty view.
    public MutableOeCancelRejectView() {
    }

    /// Fills the view. A `null` or empty id or text is recorded as absent.
    ///
    /// @param orderIdArg the order id (`NONE` when the order is unknown)
    /// @param clOrdIdArg the request's client order id, or `null`
    /// @param origClOrdIdArg the request's original client order id, or `null`
    /// @param ordStatusArg the target order's status
    /// @param responseToCancelArg `true` for a cancel request, `false` for a cancel/replace
    /// @param cancelRejectReasonArg the cancel reject reason code
    /// @param textArg the reject text, or `null`
    public void set(final CharSequence orderIdArg, final @Nullable CharSequence clOrdIdArg,
                    final @Nullable CharSequence origClOrdIdArg,
                    final OeOrdStatus ordStatusArg, final boolean responseToCancelArg,
                    final int cancelRejectReasonArg,
                    final @Nullable CharSequence textArg) {
        this.orderId = orderIdArg;
        this.hasClOrdId = clOrdIdArg != null && clOrdIdArg.length() > 0;
        this.clOrdId = clOrdIdArg != null ? clOrdIdArg : "";
        this.hasOrigClOrdId = origClOrdIdArg != null && origClOrdIdArg.length() > 0;
        this.origClOrdId = origClOrdIdArg != null ? origClOrdIdArg : "";
        this.ordStatus = ordStatusArg;
        this.responseToCancel = responseToCancelArg;
        this.cancelRejectReason = cancelRejectReasonArg;
        this.hasText = textArg != null && textArg.length() > 0;
        this.text = textArg != null ? textArg : "";
    }

    @Override
    public CharSequence orderId() {
        return orderId;
    }

    @Override
    public boolean hasClOrdId() {
        return hasClOrdId;
    }

    @Override
    public CharSequence clOrdId() {
        return clOrdId;
    }

    @Override
    public boolean hasOrigClOrdId() {
        return hasOrigClOrdId;
    }

    @Override
    public CharSequence origClOrdId() {
        return origClOrdId;
    }

    @Override
    public OeOrdStatus ordStatus() {
        return ordStatus;
    }

    @Override
    public boolean responseToCancel() {
        return responseToCancel;
    }

    @Override
    public int cancelRejectReason() {
        return cancelRejectReason;
    }

    @Override
    public boolean hasText() {
        return hasText;
    }

    @Override
    public CharSequence text() {
        return text;
    }

    /// T-0513 (ADR 056, section 5): a copy of this view that holds its own texts, for a report
    /// that is kept until its session's waiting reports are sent.
    ///
    /// @return the copy
    public MutableOeCancelRejectView copy() {
        MutableOeCancelRejectView copy = new MutableOeCancelRejectView();
        copy.orderId = orderId.toString();
        copy.hasClOrdId = hasClOrdId;
        copy.clOrdId = clOrdId.toString();
        copy.hasOrigClOrdId = hasOrigClOrdId;
        copy.origClOrdId = origClOrdId.toString();
        copy.ordStatus = ordStatus;
        copy.responseToCancel = responseToCancel;
        copy.cancelRejectReason = cancelRejectReason;
        copy.hasText = hasText;
        copy.text = text.toString();
        return copy;
    }
}
