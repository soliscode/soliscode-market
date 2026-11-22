/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Bulk operation messages. Disabled values reject with
/// `BusinessMessageReject` `BusinessRejectReason=3
/// (UnsupportedMessageType)`.
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.6.
public enum MassOpFeature implements CatalogValue {
    /// `OrderMassCancelRequest (35=q)` — cancel a set of resting orders.
    /// Implemented by T-0029 (`SessionHandler.handleMassCancel`).
    MASS_CANCEL(FeatureStatus.implemented()),
    /// `OrderMassStatusRequest (35=AF)` — bulk status query. Implemented
    /// by T-0029 (`SessionHandler.handleMassStatusRequest`).
    MASS_STATUS(FeatureStatus.implemented()),
    /// `OrderMassActionRequest (35=CA)` — admin-only bulk action
    /// (suspend/release/cancel by criteria). Implemented by T-0029
    /// (`AdminFIXHandler.handleMassAction`); routes through existing
    /// kill-switch / suspend / unsuspend admin commands.
    MASS_ACTION(FeatureStatus.implemented());

    private final FeatureStatus status;

    MassOpFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.MASS_OPERATIONS;
    }
}
