/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// Platform-side callback a dialect plugin invokes from
/// [OeFixFormatPlugin#decodeApplicationMessage] once it has decoded an inbound
/// application message into a dialect-agnostic view (F-040 / ADR-036, Rule
/// DEC-1/DEC-3). The platform implementation turns the view into a
/// `MatchingCommand`, runs `PreTradeValidator`, consults `OrderContextStore`, and
/// dispatches — all dialect-agnostic and unchanged from the pre-strangler path.
///
/// The view passed to each method is the plugin's **reusable** instance and is
/// valid only for the duration of the callback; the platform must read what it
/// needs synchronously and not retain the reference. Per-message session context
/// (allocated orderId, intSessionId, firmId, rate-limit context, the rejection
/// callback) is held by the sink implementation, set by the acceptor before
/// `decodeApplicationMessage` is invoked.
public interface OeRequestSink {

    /// Handles a decoded `NewOrderSingle (35=D)`.
    ///
    /// @param view the decoded `NewOrderSingle (35=D)`
    void onNewOrder(OeNewOrderView view);

    /// Handles a decoded `OrderCancelRequest (35=F)`.
    ///
    /// @param view the decoded `OrderCancelRequest (35=F)`
    void onCancel(OeCancelView view);

    /// Handles a decoded `OrderCancelReplaceRequest (35=G)`.
    ///
    /// @param view the decoded `OrderCancelReplaceRequest (35=G)`
    void onCancelReplace(OeCancelReplaceView view);

    /// Handles a decoded `OrderMassCancelRequest (35=q)`.
    ///
    /// @param view the decoded `OrderMassCancelRequest (35=q)`
    void onMassCancel(OeMassCancelView view);
}
