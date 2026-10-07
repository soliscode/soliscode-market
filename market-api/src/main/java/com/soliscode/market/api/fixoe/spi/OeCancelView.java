package com.soliscode.market.api.fixoe.spi;

/// Read-only, dialect-agnostic view of a decoded `OrderCancelRequest (35=F)`
/// (F-040 / ADR-036). The platform resolves `origClOrdId` to the resting order via
/// `OrderContextStore`.
public interface OeCancelView {

    /// Returns `ClOrdID (11)` — the id of this cancel request.
    ///
    /// @return `ClOrdID (11)` — the id of this cancel request
    CharSequence clOrdId();

    /// Returns `OrigClOrdID (41)` — the id of the order being cancelled.
    ///
    /// @return `OrigClOrdID (41)` — the id of the order being cancelled
    CharSequence origClOrdId();

    /// Returns `Symbol (55)`.
    ///
    /// @return `Symbol (55)`
    CharSequence symbol();
}
