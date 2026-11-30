/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Session-layer features. Affect FIX session lifecycle, not order flow.
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.12.
public enum SessionLayerFeature implements CatalogValue {
    /// `ResendRequest (35=2)` gap-fill support.
    RESEND_REQUEST(FeatureStatus.implemented()),
    /// Cancel-on-Disconnect venue capability. Per-session opt-in remains
    /// in `market.sessions[].cancel-on-disconnect`.
    CANCEL_ON_DISCONNECT(FeatureStatus.implemented()),
    /// Whether more than one FIX session may share a `firm-id`.
    MULTI_SESSION_PER_FIRM(FeatureStatus.implemented()),
    /// Password expiry / rotation policy.
    PASSWORD_EXPIRY(new FeatureStatus.Unimplemented("T-0034")),
    /// TLS on FIX listener — capability flag; cert config remains in
    /// `server.ssl.*`.
    TLS(new FeatureStatus.Unimplemented("T-0034")),
    /// FIXT.1.1 logon negotiation. T-0034 / ADR-034: the market-data acceptor
    /// negotiates `BeginString=FIXT.1.1` + `DefaultApplVerID (1137)` at Logon
    /// (via `SessionDialectResolver.resolveAtLogon`, wired through
    /// `MdLogonAuthenticationStrategy`) and validates per-message
    /// `ApplVerID (1128)` overrides (DIC-4, `SessionRejectReason=18`).
    FIXT_1_1(FeatureStatus.implemented()),
    /// Order-entry dialect negotiation. T-0181 (Feature 040 Rule NEG-5): an order-entry Logon is
    /// resolved to its dialect (`market.oe-fix.dialects`, else `default-dialect`) and checked against
    /// its `BeginString` and `DefaultApplVerID (1137)`, and the session's messages are decoded and
    /// encoded by that dialect. Off, every order-entry session uses the default dialect. Read once, at
    /// start-up; a change at run time is logged and takes effect at the next start.
    OE_DIALECT_NEGOTIATION(FeatureStatus.implemented());

    private final FeatureStatus status;

    SessionLayerFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.SESSION_LAYER;
    }
}
