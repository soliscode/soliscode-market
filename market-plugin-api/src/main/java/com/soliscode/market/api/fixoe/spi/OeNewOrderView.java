/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import org.jspecify.annotations.Nullable;

/// Read-only, dialect-agnostic view of a decoded `NewOrderSingle (35=D)` (F-040 / ADR-036).
/// The plugin fills a reusable instance during [OeFixFormatPlugin#decodeApplicationMessage],
/// mapping its dialect's tags and wire values to the fields here, and hands it to
/// [OeRequestSink#onNewOrder]. The platform reads it inside the callback to validate the order,
/// build the `MatchingCommand`, run the pre-trade checks and dispatch.
///
/// **Encodings.** Enumerated fields carry the **canonical order-entry codes** of [OeCodes], not a
/// dialect's wire values: the plugin owns the wire-value mapping (Rule DEC-2), the platform owns
/// validation (Rule OEP-5). A wire value the plugin cannot map is passed through unchanged, so
/// the platform rejects it with its usual reject text. Every optional field has a `has*()`
/// presence flag, because the platform's validation distinguishes "absent" from a zero value.
/// Prices are fixed-point at `PriceScale.UNIT` (× 10⁹).
///
/// The view is valid only during the sink callback: the plugin reuses the instance.
public interface OeNewOrderView {

    /// Returns `ClOrdID (11)` (empty if absent).
    ///
    /// @return `ClOrdID (11)` (empty if absent)
    CharSequence clOrdId();

    /// Returns whether a `Symbol (55)` was present.
    ///
    /// @return whether a `Symbol (55)` was present
    boolean hasSymbol();

    /// Returns `Symbol (55)` (empty if absent); the platform resolves it to an instrument.
    ///
    /// @return `Symbol (55)` (empty if absent); the platform resolves it to an instrument
    CharSequence symbol();

    /// Feature 041: `SecurityID (48)`, an alternative to `Symbol (55)`; empty when absent.
    ///
    /// @return the security id, or empty
    CharSequence securityId();

    /// Feature 041: `SecurityIDSource (22)`, the scheme `SecurityID` belongs to; empty when absent.
    ///
    /// @return the source's FIX value, or empty
    CharSequence securityIdSource();

    /// Returns `Side (54)`.
    ///
    /// @return the side, [OeSide#UNKNOWN] if absent or none of the others
    OeSide side();

    /// Returns the number the dialect read for `Side (54)`, whatever it is.
    ///
    /// @return the raw value, 0 if absent
    int rawSide();

    /// Returns whether an `OrdType (40)` was present.
    ///
    /// @return whether an `OrdType (40)` was present
    boolean hasOrderType();

    /// Returns `OrdType (40)`.
    ///
    /// @return the order type, [OeOrdType#UNKNOWN] if absent or none of the others
    OeOrdType orderType();

    /// Returns the number the dialect read for `OrdType (40)`, whatever it is (a letter is its character code).
    ///
    /// @return the raw value, 0 if absent
    int rawOrderType();

    /// Returns whether a `HandlInst (21)` was present.
    ///
    /// @return whether a `HandlInst (21)` was present
    boolean hasHandlInst();

    /// Returns the canonical handling-instruction code ([OeCodes#HANDL_INST_AUTOMATED_PRIVATE] is the only
    /// accepted value); 0 if absent.
    ///
    /// @return the canonical handling-instruction code ([OeCodes#HANDL_INST_AUTOMATED_PRIVATE] is the only
    ///         accepted value); 0 if absent
    int handlInst();

    /// Returns whether a `TimeInForce (59)` was present (the platform applies the default when it is not).
    ///
    /// @return whether a `TimeInForce (59)` was present (the platform applies the default when it is not)
    boolean hasTimeInForce();

    /// Returns `TimeInForce (59)`.
    ///
    /// @return the time in force, [OeTimeInForce#UNKNOWN] if absent or none of the others
    OeTimeInForce timeInForce();

    /// Returns the number the dialect read for `TimeInForce (59)`, whatever it is.
    ///
    /// @return the raw value, 0 if absent
    int rawTimeInForce();

    /// Returns whether a `Price (44)` was present.
    ///
    /// @return whether a `Price (44)` was present
    boolean hasPrice();

    /// Returns the limit price, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent).
    ///
    /// @return the limit price, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent)
    long price();

    /// Returns whether a `PriceType (423)` was present, an empty one included (T-0482).
    ///
    /// @return whether a `PriceType (423)` was present
    boolean hasPriceType();

    /// Returns what the order's prices mean, `PriceType (423)` (T-0482). The prices are as sent:
    /// the platform converts them to the instrument's own, or refuses the order.
    ///
    /// @return the price type, [OePriceType#UNKNOWN] if absent or none of the others
    OePriceType priceType();

    /// Returns `PriceType (423)` as sent (T-0482).
    ///
    /// @return the raw value (empty if absent)
    CharSequence rawPriceType();

    /// Returns whether a `StopPx (99)` was present.
    ///
    /// @return whether a `StopPx (99)` was present
    boolean hasStopPx();

    /// Returns the stop trigger price, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent).
    ///
    /// @return the stop trigger price, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent)
    long stopPx();

    /// Returns `OrderQty (38)` in whole units (0 if absent).
    ///
    /// @return `OrderQty (38)` in whole units (0 if absent)
    long orderQty();

    /// Returns whether a `MaxFloor (111)` (iceberg display quantity) was present.
    ///
    /// @return whether a `MaxFloor (111)` (iceberg display quantity) was present
    boolean hasDisplayQty();

    /// Returns the iceberg display quantity (0 if absent).
    ///
    /// @return the iceberg display quantity (0 if absent)
    long displayQty();

    /// Returns whether a `MinQty (110)` was present.
    ///
    /// @return whether a `MinQty (110)` was present
    boolean hasMinQty();

    /// Returns the minimum fill quantity (0 if absent).
    ///
    /// @return the minimum fill quantity (0 if absent)
    long minQty();

    /// Returns whether a `QtyType (854)` was present, an empty one included (T-0483).
    ///
    /// @return whether a `QtyType (854)` was present
    boolean hasQtyType();

    /// Returns what the order's quantities count, `QtyType (854)` (T-0483). The quantities are as
    /// sent: the platform takes them as the venue's own or refuses the order.
    ///
    /// @return the quantity type, [OeQtyType#UNKNOWN] if absent or none of the others
    OeQtyType qtyType();

    /// Returns `QtyType (854)` as sent (T-0483).
    ///
    /// @return the raw value (empty if absent)
    CharSequence rawQtyType();

    /// Returns whether a `ContractMultiplier (231)` was present, an empty one included (T-0483).
    ///
    /// @return whether a `ContractMultiplier (231)` was present
    boolean hasContractMultiplier();

    /// Returns `ContractMultiplier (231)` as sent (T-0483): the size of the client's contract, which the
    /// platform compares with the instrument's. A repeated one is empty, so the platform refuses it.
    ///
    /// @return the raw value (empty if absent)
    CharSequence rawContractMultiplier();

    /// Returns how many times `NoTradingSessions (386)` came (T-0485). The dialect reads the group's fields
    /// as they come, without its structure; the platform checks its shape.
    ///
    /// @return how many times 386 came
    int noTradingSessionsCount();

    /// Returns the first `NoTradingSessions (386)` as sent (T-0485).
    ///
    /// @return the raw value (empty if absent)
    CharSequence rawNoTradingSessions();

    /// Returns how many times `TradingSessionID (336)` came (T-0485): one for each entry of the group that has it.
    ///
    /// @return how many times 336 came
    int tradingSessionIdCount();

    /// Returns the first `TradingSessionID (336)` as sent (T-0485). What a session means is the platform's.
    ///
    /// @return the raw value (empty if absent)
    CharSequence rawTradingSessionId();

    /// Returns how many times `TradingSessionSubID (625)` came (T-0485).
    ///
    /// @return how many times 625 came
    int tradingSessionSubIdCount();

    /// Returns the first `TradingSessionSubID (625)` as sent (T-0485).
    ///
    /// @return the raw value (empty if absent)
    CharSequence rawTradingSessionSubId();

    /// Returns whether every `TradingSessionID (336)` and `TradingSessionSubID (625)` came in its group (T-0485):
    /// straight after the `NoTradingSessions (386)` or the entry's field before it, a 336 first in its entry,
    /// with no other field between. A field out of place is a group the platform refuses.
    ///
    /// @return whether the group's fields are in place; `true` when none came
    boolean tradingSessionsInPlace();

    /// Returns whether an `Account (1)` was present.
    ///
    /// @return whether an `Account (1)` was present
    boolean hasAccount();

    /// Returns `Account (1)` (empty if absent).
    ///
    /// @return `Account (1)` (empty if absent)
    CharSequence account();

    /// Returns whether an `ExecInst (18)` was present.
    ///
    /// @return whether an `ExecInst (18)` was present
    boolean hasExecInst();

    /// Returns whether the request has an execution instruction. [OeExecInst#UNKNOWN] is one the
    /// dialect does not map, or a malformed `ExecInst (18)`.
    ///
    /// @param instruction the instruction
    /// @return whether the request has it
    boolean execInst(OeExecInst instruction);

    /// Returns `ExecInst (18)` as sent.
    ///
    /// @return the raw value (empty if absent)
    CharSequence rawExecInst();

    /// Returns whether a `PegPriceType (1094)` was present.
    ///
    /// @return whether a `PegPriceType (1094)` was present
    boolean hasPegPriceType();

    /// Returns the canonical peg-price-type code ([OeCodes] `PEG_*`); 0 if absent.
    ///
    /// @return the canonical peg-price-type code ([OeCodes] `PEG_*`); 0 if absent
    int pegPriceType();

    /// Returns whether a `PegOffsetValue (211)` was present.
    ///
    /// @return whether a `PegOffsetValue (211)` was present
    boolean hasPegOffset();

    /// Returns the signed peg offset in ticks (0 if absent).
    ///
    /// @return the signed peg offset in ticks (0 if absent)
    int pegOffset();

    /// Returns whether a `PegLimitPrice (1096)` was present.
    ///
    /// @return whether a `PegLimitPrice (1096)` was present
    boolean hasPegLimitPrice();

    /// Returns the peg price limit, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent).
    ///
    /// @return the peg price limit, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent)
    long pegLimitPrice();

    /// Returns whether an `ExpireDate (432)` was present.
    ///
    /// @return whether an `ExpireDate (432)` was present
    boolean hasExpireDate();

    /// Returns `ExpireDate (432)` as `YYYYMMDD` (empty if absent).
    ///
    /// @return `ExpireDate (432)` as `YYYYMMDD` (empty if absent)
    CharSequence expireDate();

    /// Returns whether an `ExpireTime (126)` was present (T-0230). A dialect that does not carry
    /// the field reports `false`.
    ///
    /// @return whether an `ExpireTime (126)` was present
    boolean hasExpireTime();

    /// Returns `ExpireTime (126)` as a FIX UTC timestamp, `YYYYMMDD-HH:MM:SS[.sss]` (empty if
    /// absent).
    ///
    /// @return `ExpireTime (126)`, or empty
    CharSequence expireTime();

    /// T-0288: why a price or quantity in the message cannot be held exactly, or `null` when every
    /// one can. The plugin converts each with [OeDecimals] and never truncates or rounds; on the
    /// first that fails it keeps the text ([OeDecimals#tooManyDecimals], [OeDecimals#tooLarge],
    /// [OeDecimals#notWhole], [OeDecimals#PEG_OFFSET_NOT_WHOLE_TICKS]), and the platform rejects
    /// the order with it before any other check.
    ///
    /// @return the reject text, or `null`
    @Nullable String inexactValue();

    /// T-0288: whether [#inexactValue] is a value too large to hold (rejected as exceeding a
    /// limit) rather than one with too many decimals.
    ///
    /// @return `true` for a value too large to hold
    boolean inexactValueTooLarge();

    /// Returns whether a `ThrottleInst (1685)` was present (Rule CAP-3).
    ///
    /// @return whether a `ThrottleInst (1685)` was present
    boolean hasThrottleInst();

    /// Returns the `ThrottleInst (1685)` code.
    ///
    /// @return the `ThrottleInst (1685)` code (0 if absent)
    int throttleInst();

    /// Returns the one thing the dialect finds wrong with the request. The dialect says what is
    /// wrong, and the platform decides the answer (Rule OEP-5).
    ///
    /// @return the problem, or `null` for none
    @Nullable OeRequestProblem problem();
}
