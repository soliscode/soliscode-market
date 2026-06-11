package com.soliscode.market.api.fixoe.spi;

/// Read-only, dialect-agnostic view of a decoded `OrderCancelReplaceRequest
/// (35=G)` (F-040 / ADR-036) — the new-order fields of the replacement plus the
/// `OrigClOrdID` of the order being replaced. Field encodings match
/// [OeNewOrderView].
public interface OeCancelReplaceView {

    /// Returns `ClOrdID (11)` — the id of the replacement.
    ///
    /// @return `ClOrdID (11)` — the id of the replacement
    CharSequence clOrdId();

    /// Returns `OrigClOrdID (41)` — the id of the order being replaced.
    ///
    /// @return `OrigClOrdID (41)` — the id of the order being replaced
    CharSequence origClOrdId();

    /// Returns `Symbol (55)`.
    ///
    /// @return `Symbol (55)`
    CharSequence symbol();

    /// Returns domain side: 0=Buy, 1=Sell.
    ///
    /// @return domain side: 0=Buy, 1=Sell
    int side();

    /// Returns domain `OrderType` wire value.
    ///
    /// @return domain `OrderType` wire value
    int orderType();

    /// Returns domain `TimeInForce` wire value.
    ///
    /// @return domain `TimeInForce` wire value
    int timeInForce();

    /// Returns whether a `Price (44)` was present.
    ///
    /// @return whether a `Price (44)` was present
    boolean hasPrice();

    /// Returns limit price, fixed-point ×10,000 (0 if absent).
    ///
    /// @return limit price, fixed-point ×10,000 (0 if absent)
    long price();

    /// Returns whether a `StopPx (99)` was present.
    ///
    /// @return whether a `StopPx (99)` was present
    boolean hasStopPx();

    /// Returns stop trigger price, fixed-point ×10,000 (0 if absent).
    ///
    /// @return stop trigger price, fixed-point ×10,000 (0 if absent)
    long stopPx();

    /// Returns `OrderQty (38)` in shares.
    ///
    /// @return `OrderQty (38)` in shares
    long orderQty();

    /// Returns whether a `MaxFloor (111)` was present.
    ///
    /// @return whether a `MaxFloor (111)` was present
    boolean hasDisplayQty();

    /// Returns iceberg display clip size (0 if not iceberg).
    ///
    /// @return iceberg display clip size (0 if not iceberg)
    long displayQty();

    /// Returns whether a `MinQty (110)` was present.
    ///
    /// @return whether a `MinQty (110)` was present
    boolean hasMinQty();

    /// Returns minimum fill quantity (0 if absent).
    ///
    /// @return minimum fill quantity (0 if absent)
    long minQty();

    /// Returns whether an `Account (1)` was present.
    ///
    /// @return whether an `Account (1)` was present
    boolean hasAccount();

    /// Returns `Account (1)` (empty if absent).
    ///
    /// @return `Account (1)` (empty if absent)
    CharSequence account();

    /// Returns `ExecInst (18)` flags bitmask.
    ///
    /// @return `ExecInst (18)` flags bitmask
    int execInstFlags();

    /// Returns `PegType` wire byte.
    ///
    /// @return `PegType` wire byte
    byte pegType();

    /// Returns signed peg tick offset (0 if absent).
    ///
    /// @return signed peg tick offset (0 if absent)
    int pegOffset();

    /// Returns peg price cap, fixed-point ×10,000 (0 if absent).
    ///
    /// @return peg price cap, fixed-point ×10,000 (0 if absent)
    long pegLimitPrice();

    /// Returns raw FIX `ExpireDate (432)` for GTD (empty if absent).
    ///
    /// @return raw FIX `ExpireDate (432)` for GTD (empty if absent)
    CharSequence expireDate();
}
