/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.features;

import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.features.CatalogValue;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;

/// Static immutable lookup from FIX `MsgType` (the value of tag 35) to
/// its venue feature catalog entry, scoped to **business-port** message
/// types (order-entry / market-data / RFQ / drop-copy ports).
///
/// Used by `SessionHandler.onMessage` and `FIXTranslator` to translate
/// "this MsgType arrived" into "is `(QUOTE_MANAGEMENT, RFQ)` enabled?"
/// for catalog-vocabulary rejection messages (Feature 034 R-04 / §3).
///
/// Excludes:
///   - FIX 4.4 baseline session messages (Logon, Logout, Heartbeat,
///     ResendRequest, etc.) — these are unconditionally accepted.
///   - `NewOrderSingle (35=D)`, `OrderCancelRequest (35=F)`,
///     `OrderCancelReplaceRequest (35=G)`, `OrderStatusRequest (35=H)` —
///     these are gated at the *field* level inside `FIXTranslator`,
///     not at the MsgType level.
///   - Admin-port MsgTypes — handled by `AdminMsgTypeFeatureMap` in
///     `market-admin`.
public final class SessionMsgTypeFeatureMap {

    private static final Map<String, CatalogValue> MAP = Map.ofEntries(
            // Mass operations (T-0029)
            Map.entry("q",  MassOpFeature.MASS_CANCEL),
            Map.entry("AF", MassOpFeature.MASS_STATUS),
            // 35=CA is admin-only on the business port: the venue MAY
            // enable MASS_ACTION but the order-entry/market-data ports
            // are not authorised to invoke it. Listed here so the
            // catalog gate produces the right reject-reason code via
            // `isAdminOnly(msgType)` (T-0042 / Feature 034 §3).
            Map.entry("CA", MassOpFeature.MASS_ACTION),

            // Quote management
            Map.entry("R",  QuoteFeature.RFQ),                  // QuoteRequest
            Map.entry("i",  QuoteFeature.MASS_QUOTE),
            Map.entry("a",  QuoteFeature.QUOTE_STATUS_REQUEST),

            // Cross / multi-leg (T-0031)
            Map.entry("s",  CrossMultilegFeature.CROSS),
            Map.entry("AB", CrossMultilegFeature.MULTILEG),
            Map.entry("AC", CrossMultilegFeature.MULTILEG),     // MultilegOrderCancelReplace
            Map.entry("c",  CrossMultilegFeature.SECURITY_DEFINITION_REQUEST),
            Map.entry("d",  CrossMultilegFeature.SECURITY_DEFINITION_REQUEST),
            // Feature 041 (T-0294): instrument discovery.
            Map.entry("x",  CrossMultilegFeature.SECURITY_LIST_REQUEST),
            Map.entry("y",  CrossMultilegFeature.SECURITY_LIST_REQUEST),

            // Post-trade (T-0033)
            Map.entry("J",  PostTradeFeature.ALLOCATION),
            Map.entry("P",  PostTradeFeature.ALLOCATION),
            Map.entry("AS", PostTradeFeature.ALLOCATION),
            Map.entry("AT", PostTradeFeature.ALLOCATION),
            Map.entry("AK", PostTradeFeature.CONFIRMATION),
            Map.entry("AU", PostTradeFeature.CONFIRMATION),
            Map.entry("BH", PostTradeFeature.CONFIRMATION));

    /// MsgTypes that the venue MAY enable in the catalog but are
    /// **not** valid on the business port (order-entry / market-data /
    /// RFQ / drop-copy). When such a MsgType arrives:
    ///
    /// - If the catalog *disables* the feature: the standard
    ///   `BusinessRejectReason=3 (UnsupportedMessageType)` path wins —
    ///   the venue itself does not accept the message.
    /// - If the catalog *enables* the feature: emit
    ///   `BusinessRejectReason=6 (Application Not Available)` with a
    ///   `Text (58)` explaining the message belongs on the admin port.
    ///   Per FIX 4.4 §3 reject-response semantics.
    ///
    /// v1 contains only `CA (OrderMassActionRequest)` — the admin-only
    /// mass-action MsgType. Future tasks may add `35=BE UserRequest`,
    /// `35=g TradingSessionStatusRequest` and other admin-port
    /// MsgTypes here as they become catalog-gated.
    private static final Set<String> ADMIN_ONLY_MSG_TYPES = Set.of("CA");

    private SessionMsgTypeFeatureMap() {
        // utility class
    }

    /// Returns the catalog value associated with `msgType`, or `null`
    /// if the MsgType is not catalog-gated (FIX baseline, D/F/G/H, etc.).
    ///
    /// @param msgType FIX `MsgType` string (e.g. `"q"`, `"AB"`)
    /// @return associated catalog value or `null`
    public static @Nullable CatalogValue lookup(final String msgType) {
        return MAP.get(msgType);
    }

    /// Returns `true` if `msgType` is in the admin-only set (T-0042) —
    /// catalog-gated AND not valid on the business port. The caller
    /// (`SessionHandler.onMessage`) uses this to choose between
    /// `BusinessRejectReason=3` (catalog-disabled) and
    /// `BusinessRejectReason=6` (catalog-enabled but wrong port).
    ///
    /// @param msgType FIX `MsgType` string
    /// @return `true` if the MsgType is admin-only on the business port
    public static boolean isAdminOnly(final String msgType) {
        return ADMIN_ONLY_MSG_TYPES.contains(msgType);
    }
}
