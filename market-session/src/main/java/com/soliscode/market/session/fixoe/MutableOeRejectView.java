/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import com.soliscode.market.api.fixoe.spi.OeRejectView;

/// Reusable, mutable [OeRejectView] the platform fills when it rejects an inbound application
/// message at the business level (F-040 / ADR-036, Rule DEC-4).
///
/// Thread safety: not thread-safe; one instance per sending thread.
public final class MutableOeRejectView implements OeRejectView {

    private CharSequence refMsgType = "";
    private int businessRejectReason;
    private boolean hasRefId;
    private CharSequence refId = "";
    private boolean hasText;
    private CharSequence text = "";
    private boolean hasRefSeqNum;
    private int refSeqNum;

    /// Creates an empty view.
    public MutableOeRejectView() {
    }

    /// Fills the view (no referenced id).
    ///
    /// @param refMsgTypeArg the rejected message's type
    /// @param businessRejectReasonArg the business reject reason code
    /// @param textArg the reject text (empty for none)
    public void set(final CharSequence refMsgTypeArg, final int businessRejectReasonArg,
                    final CharSequence textArg) {
        this.refMsgType = refMsgTypeArg;
        this.businessRejectReason = businessRejectReasonArg;
        this.hasRefId = false;
        this.refId = "";
        this.hasText = textArg.length() > 0;
        this.text = textArg;
        this.hasRefSeqNum = false;
        this.refSeqNum = 0;
    }

    /// T-0301 — Fills the view with the id the rejected message carried (BusinessRejectRefID).
    ///
    /// @param refMsgTypeArg the rejected message's type
    /// @param businessRejectReasonArg the business reject reason code
    /// @param refIdArg the rejected message's id (empty for none)
    /// @param textArg the reject text (empty for none)
    public void set(final CharSequence refMsgTypeArg, final int businessRejectReasonArg,
                    final CharSequence refIdArg, final CharSequence textArg) {
        set(refMsgTypeArg, businessRejectReasonArg, textArg);
        this.hasRefId = refIdArg.length() > 0;
        this.refId = refIdArg;
    }

    @Override
    public CharSequence refMsgType() {
        return refMsgType;
    }

    @Override
    public int businessRejectReason() {
        return businessRejectReason;
    }

    @Override
    public boolean hasRefId() {
        return hasRefId;
    }

    @Override
    public CharSequence refId() {
        return refId;
    }

    @Override
    public boolean hasText() {
        return hasText;
    }

    @Override
    public CharSequence text() {
        return text;
    }

    /// Sets the rejected message's number, after [#set].
    ///
    /// @param refSeqNumArg its `MsgSeqNum`
    public void refSeqNum(final int refSeqNumArg) {
        this.refSeqNum = refSeqNumArg;
        this.hasRefSeqNum = true;
    }

    @Override
    public boolean hasRefSeqNum() {
        return hasRefSeqNum;
    }

    @Override
    public int refSeqNum() {
        return refSeqNum;
    }
}
