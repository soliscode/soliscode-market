/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Cancel reason code for Feature 028 audit trail cancel reason classification.
/// 12 values covering all reasons a resting order may be cancelled.
public enum CancelReasonCode {
    /// Cancelled by explicit client cancel request.
    CLIENT_REQUEST,
    /// Cancelled due to session disconnect (cancel-on-disconnect policy).
    CANCEL_ON_DISCONNECT,
    /// Cancelled by session-level kill switch.
    KILL_SWITCH_SESSION,
    /// Cancelled by firm-level kill switch.
    KILL_SWITCH_FIRM,
    /// Cancelled by account-level kill switch.
    KILL_SWITCH_ACCOUNT,
    /// GTD order expired past its designated time.
    GTD_EXPIRED,
    /// DAY order expired at end of trading day.
    DAY_EXPIRED,
    /// Residual quantity of an IOC order cancelled after partial fill.
    IOC_RESIDUAL,
    /// FOK order cancelled because it could not be completely filled.
    FOK_UNFILLED,
    /// Original order cancelled due to cancel-replace.
    REPLACED,
    /// Cancelled at market open (e.g. incompatible order type).
    MARKET_OPEN_CANCEL,
    /// Cancelled at market close.
    MARKET_CLOSE_CANCEL
}
