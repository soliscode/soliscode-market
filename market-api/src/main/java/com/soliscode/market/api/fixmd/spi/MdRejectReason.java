/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi;

/// Canonical platform-side reason for rejecting a `MarketDataRequest (35=V)`.
///
/// Plugins translate these to dialect-specific `MDReqRejReason (281)` codes and
/// optional `Text (58)` tokens in [MdFixFormatPlugin#encodeMdRequestReject].
public enum MdRejectReason {

    /// The requested `Symbol` / `SecurityID` is not a known instrument at this venue.
    UNKNOWN_SYMBOL,

    /// The session is not entitled to receive market data for the requested instrument.
    UNAUTHORIZED,

    /// The session has exceeded its configured maximum number of concurrent
    /// subscriptions.
    SUBSCRIPTION_LIMIT_EXCEEDED,

    /// The `MDReqID` is already in use by an active subscription on this session.
    DUPLICATE_MDREQID,

    /// The feature is configured off or unavailable in the current deployment topology.
    FEATURE_NOT_ENABLED
}
