/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Quote-driven workflow messages. Disabled values reject with
/// `BusinessMessageReject` `BusinessRejectReason=3
/// (UnsupportedMessageType)`.
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.7.
public enum QuoteFeature implements CatalogValue {
    /// Request For Quote — `QuoteRequest (35=R)` plus the quote/response
    /// flow. The legacy `market.rfq.enabled` is the deprecation alias.
    RFQ(FeatureStatus.implemented()),
    /// Request For Stream — RFQ with `SubscriptionRequestType=Snapshot+Updates`.
    /// Requires RFQ.
    RFS(new FeatureStatus.Unimplemented("T-0018")),
    /// `MassQuote (35=i)`. Requires RFQ.
    MASS_QUOTE(new FeatureStatus.Unimplemented("T-0032")),
    /// `QuoteStatusRequest (35=a)`: where a session's RFQs and quotes stand (T-0303,
    /// api-contracts "RFQ over FIX 4.4", 9). Requires RFQ.
    QUOTE_STATUS_REQUEST(FeatureStatus.implemented());

    private final FeatureStatus status;

    QuoteFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.QUOTE_MANAGEMENT;
    }
}
