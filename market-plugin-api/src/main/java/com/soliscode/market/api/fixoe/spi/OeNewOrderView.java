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
    default CharSequence securityId() {
        return "";
    }

    /// Feature 041: `SecurityIDSource (22)`, the scheme `SecurityID` belongs to; empty when absent.
    ///
    /// @return the source's FIX value, or empty
    default CharSequence securityIdSource() {
        return "";
    }

    /// Returns the canonical side code ([OeCodes] `SIDE_*`); 0 if absent, and an unrecognised wire value is
    /// passed through so the platform rejects it.
    ///
    /// @return the canonical side code ([OeCodes] `SIDE_*`); 0 if absent, and an unrecognised wire value is
    ///         passed through so the platform rejects it
    int side();

    /// Returns whether an `OrdType (40)` was present.
    ///
    /// @return whether an `OrdType (40)` was present
    boolean hasOrderType();

    /// Returns the canonical order-type code ([OeCodes] `ORD_TYPE_*`); an unrecognised wire value is passed
    /// through so the platform rejects it.
    ///
    /// @return the canonical order-type code ([OeCodes] `ORD_TYPE_*`); an unrecognised wire value is passed
    ///         through so the platform rejects it
    int orderType();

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

    /// Returns the canonical time-in-force code ([OeCodes] `TIF_*`); 0 if absent.
    ///
    /// @return the canonical time-in-force code ([OeCodes] `TIF_*`); 0 if absent
    int timeInForce();

    /// Returns whether a `Price (44)` was present.
    ///
    /// @return whether a `Price (44)` was present
    boolean hasPrice();

    /// Returns the limit price, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent).
    ///
    /// @return the limit price, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent)
    long price();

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

    /// Returns the execution instructions in canonical form: the space-separated FIX `ExecInst (18)` flag
    /// characters (empty if absent). The platform parses and validates them.
    ///
    /// @return the execution instructions in canonical form: the space-separated FIX `ExecInst (18)` flag
    ///         characters (empty if absent). The platform parses and validates them
    CharSequence execInst();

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
    default boolean hasExpireTime() {
        return false;
    }

    /// Returns `ExpireTime (126)` as a FIX UTC timestamp, `YYYYMMDD-HH:MM:SS[.sss]` (empty if
    /// absent).
    ///
    /// @return `ExpireTime (126)`, or empty
    default CharSequence expireTime() {
        return "";
    }

    /// T-0288: why a price or quantity in the message cannot be held exactly, or `null` when every
    /// one can. The plugin converts each with [OeDecimals] and never truncates or rounds; on the
    /// first that fails it keeps the text ([OeDecimals#tooManyDecimals], [OeDecimals#tooLarge],
    /// [OeDecimals#notWhole], [OeDecimals#PEG_OFFSET_NOT_WHOLE_TICKS]), and the platform rejects
    /// the order with it before any other check.
    ///
    /// @return the reject text, or `null`
    default @Nullable String inexactValue() {
        return null;
    }

    /// T-0288: whether [#inexactValue] is a value too large to hold (rejected as exceeding a
    /// limit) rather than one with too many decimals.
    ///
    /// @return `true` for a value too large to hold
    default boolean inexactValueTooLarge() {
        return false;
    }
}
