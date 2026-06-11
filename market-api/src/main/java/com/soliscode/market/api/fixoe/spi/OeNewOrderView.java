package com.soliscode.market.api.fixoe.spi;

/// Read-only, dialect-agnostic view of a decoded `NewOrderSingle (35=D)` (F-040 /
/// ADR-036). The plugin populates a reusable instance during
/// [OeFixFormatPlugin#decodeApplicationMessage] — mapping its dialect's tag set +
/// wire values to these domain fields — and hands it to
/// [OeRequestSink#onNewOrder]; the platform reads it (within the callback) to
/// build the `MatchingCommand`, run pre-trade checks, and dispatch.
///
/// Domain encodings match `OrderContext`: `side` 0=Buy/1=Sell; `orderType` /
/// `timeInForce` are the domain `OrderType` / `TimeInForce` wire values; prices
/// are fixed-point scaled ×10,000; `pegType` is the `PegType` wire byte. Optional
/// fields use `has*()` guards where `0` is ambiguous.
public interface OeNewOrderView {

    /// Returns `ClOrdID (11)`.
    ///
    /// @return `ClOrdID (11)`
    CharSequence clOrdId();

    /// Returns `Symbol (55)` (the platform resolves it to an instrumentId).
    ///
    /// @return `Symbol (55)` (the platform resolves it to an instrumentId)
    CharSequence symbol();

    /// Returns domain side: 0=Buy, 1=Sell.
    ///
    /// @return domain side: 0=Buy, 1=Sell
    int side();

    /// Returns domain `OrderType` wire value (0=Limit … 9=LOC).
    ///
    /// @return domain `OrderType` wire value (0=Limit … 9=LOC)
    int orderType();

    /// Returns domain `TimeInForce` wire value (0=DAY … 6=GTD).
    ///
    /// @return domain `TimeInForce` wire value (0=DAY … 6=GTD)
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

    /// Returns whether a `MaxFloor (111)` (iceberg display) was present.
    ///
    /// @return whether a `MaxFloor (111)` (iceberg display) was present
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

    /// Returns `ExecInst (18)` flags bitmask (domain `ExecInstFlags`).
    ///
    /// @return `ExecInst (18)` flags bitmask (domain `ExecInstFlags`)
    int execInstFlags();

    /// Returns `PegType` wire byte (0=NONE … 5=LAST_PEG).
    ///
    /// @return `PegType` wire byte (0=NONE … 5=LAST_PEG)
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
