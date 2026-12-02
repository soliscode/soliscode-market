/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import com.soliscode.market.api.InstrumentReference;

/// Read-only, dialect-agnostic source view of an `ExecutionReport (35=8)` (F-040 /
/// ADR-036). The platform fills a reusable instance from a matching event +
/// `OrderContext` and passes it to
/// [OeFixFormatPlugin#encodeExecutionReportBody]; the plugin reads it and emits
/// its dialect's wire bytes — mapping [OeExecType] / [OeOrdStatus] / side /
/// orderType / timeInForce / peg to its own wire values and tag numbers, and
/// applying its own price scale.
///
/// Prices are fixed-point at `PriceScale.UNIT` (× 10⁹) in the domain; the plugin applies its dialect
/// scale on encode. Optional fields use `has*()` guards. A **reject** report for an order the
/// venue never accepted carries only what the request supplied: [#hasOrderDetails()] is
/// `false` and the client order id and symbol are present only if the request had them.
public interface OeExecReportView {

    /// Returns server order id (`OrderID (37)` source).
    ///
    /// @return server order id (`OrderID (37)` source)
    long orderId();

    /// Returns platform-generated `ExecID (17)`.
    ///
    /// @return platform-generated `ExecID (17)`
    CharSequence execId();

    /// Returns domain execution type.
    ///
    /// @return domain execution type
    OeExecType execType();

    /// Returns domain order status.
    ///
    /// @return domain order status
    OeOrdStatus ordStatus();

    /// Returns whether a `ClOrdID (11)` applies (always, except a reject of a request that had none).
    ///
    /// @return whether a `ClOrdID (11)` applies (always, except a reject of a request that had none)
    boolean hasClOrdId();

    /// Returns `ClOrdID (11)`.
    ///
    /// @return `ClOrdID (11)`
    CharSequence clOrdId();

    /// Returns whether an `OrigClOrdID (41)` applies (replace).
    ///
    /// @return whether an `OrigClOrdID (41)` applies (replace)
    boolean hasOrigClOrdId();

    /// Returns `OrigClOrdID (41)` (empty if not a replace).
    ///
    /// @return `OrigClOrdID (41)` (empty if not a replace)
    CharSequence origClOrdId();

    /// Returns whether an `ExecRefID (19)` applies (trade bust/correct).
    ///
    /// @return whether an `ExecRefID (19)` applies (trade bust/correct)
    boolean hasExecRefId();

    /// Returns referenced fill id for bust/correct (0 if absent).
    ///
    /// @return referenced fill id for bust/correct (0 if absent)
    long execRefId();

    /// Returns whether a `Symbol (55)` applies (always, except a reject of a request that had none).
    ///
    /// @return whether a `Symbol (55)` applies (always, except a reject of a request that had none)
    boolean hasSymbol();

    /// Returns `Symbol (55)`.
    ///
    /// @return `Symbol (55)`
    CharSequence symbol();

    /// Feature 041: the instrument's reference data, written after Symbol as the Instrument
    /// component's SecurityID, SecurityIDSource, SecurityType, MaturityDate, IssueDate and
    /// CouponRate; [InstrumentReference#NONE] writes none of them.
    ///
    /// @return the reference data
    InstrumentReference instrumentReference();

    /// Returns the order's side when the report has the order's details ([#hasOrderDetails()]), else
    /// the request's.
    ///
    /// @return the side, [OeSide#UNKNOWN] if the request's is absent or none of the others
    OeSide side();

    /// Returns the raw value of [#side()]: on a report without the order's details, what the request
    /// sent, which a dialect can echo.
    ///
    /// @return the raw value, 0 if the request had none
    int rawSide();

    /// Returns the venue's internal order type (its `OrderType` wire value). Each dialect writes its
    /// own code for it.
    ///
    /// @return the venue's internal order type
    int orderType();

    /// Returns order quantity.
    ///
    /// @return order quantity
    long orderQty();

    /// Returns whether a limit price applies.
    ///
    /// @return whether a limit price applies
    boolean hasPrice();

    /// Returns limit price, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent).
    ///
    /// @return limit price, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent)
    long price();

    /// Returns the order's time in force.
    ///
    /// @return the time in force, [OeTimeInForce#UNKNOWN] if none of the others
    OeTimeInForce timeInForce();

    /// Returns the number the order keeps for its time in force, whatever it is.
    ///
    /// @return the raw value
    int rawTimeInForce();

    /// Returns whether a stop price applies.
    ///
    /// @return whether a stop price applies
    boolean hasStopPx();

    /// Returns stop price, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent).
    ///
    /// @return stop price, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent)
    long stopPx();

    /// Returns raw FIX `ExpireDate (432)` for GTD (empty if absent).
    ///
    /// @return raw FIX `ExpireDate (432)` for GTD (empty if absent)
    CharSequence expireDate();

    /// Returns cumulative filled quantity (`CumQty (14)`).
    ///
    /// @return cumulative filled quantity (`CumQty (14)`)
    long cumQty();

    /// Returns remaining open quantity (`LeavesQty (151)`).
    ///
    /// @return remaining open quantity (`LeavesQty (151)`)
    long leavesQty();

    /// Returns average fill price, fixed-point at `PriceScale.UNIT` (× 10⁹) (`AvgPx (6)`).
    ///
    /// @return average fill price, fixed-point at `PriceScale.UNIT` (× 10⁹) (`AvgPx (6)`)
    long avgPx();

    /// Returns whether this report carries a fill (`LastPx`/`LastQty`).
    ///
    /// @return whether this report carries a fill (`LastPx`/`LastQty`)
    boolean hasFill();

    /// Returns last fill price, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if no fill).
    ///
    /// @return last fill price, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if no fill)
    long lastPx();

    /// Returns last fill quantity (0 if no fill).
    ///
    /// @return last fill quantity (0 if no fill)
    long lastQty();

    /// Returns whether a `TradeReportID (571)` applies.
    ///
    /// @return whether a `TradeReportID (571)` applies
    boolean hasTradeReportId();

    /// Returns fill id for `TradeReportID (571)` (0 if absent).
    ///
    /// @return fill id for `TradeReportID (571)` (0 if absent)
    long tradeReportId();

    /// Returns the log incarnation of the trade of [#tradeReportId] (plugin API 4.0.0, T-0511): the
    /// trade's id is the two together, and the fill id alone can repeat after the matching shard's
    /// log is emptied or restored. A FIX encoder writes them as one text, the 22 characters of
    /// `VenueIds.tradeId`. 0 where the venue has no log incarnation (the fill id is then the id).
    ///
    /// @return the trade's log incarnation, or 0
    long tradeIncarnation();

    /// Returns whether an `Account (1)` applies.
    ///
    /// @return whether an `Account (1)` applies
    boolean hasAccount();

    /// Returns `Account (1)` (empty if absent).
    ///
    /// @return `Account (1)` (empty if absent)
    CharSequence account();

    /// Returns whether the order has an execution instruction.
    ///
    /// @param instruction the instruction; [OeExecInst#UNKNOWN] is never one
    /// @return whether the order has it
    boolean execInst(OeExecInst instruction);

    /// Returns `PegType` wire byte.
    ///
    /// @return `PegType` wire byte
    byte pegType();

    /// Returns signed peg tick offset (0 if absent).
    ///
    /// @return signed peg tick offset (0 if absent)
    int pegOffset();

    /// Returns peg price cap, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent).
    ///
    /// @return peg price cap, fixed-point at `PriceScale.UNIT` (× 10⁹) (0 if absent)
    long pegLimitPrice();

    /// Returns whether a `Text (58)` applies.
    ///
    /// @return whether a `Text (58)` applies
    boolean hasText();

    /// Returns `Text (58)` (empty if absent).
    ///
    /// @return `Text (58)` (empty if absent)
    CharSequence text();

    /// Returns whether the order's shape applies: order type, quantity, time in force, handling instruction
    /// and transaction time. `false` on a reject of an order the venue never accepted.
    ///
    /// @return whether the order's shape applies: order type, quantity, time in force, handling instruction
    ///         and transaction time. `false` on a reject of an order the venue never accepted
    boolean hasOrderDetails();

    /// Returns the transaction time, epoch milliseconds UTC (`TransactTime (60)`); meaningful when
    /// [#hasOrderDetails()].
    ///
    /// @return the transaction time, epoch milliseconds UTC (`TransactTime (60)`); meaningful when
    ///         [#hasOrderDetails()]
    long transactTimeMillis();

    /// Returns whether an `OrdRejReason (103)` applies (reject reports).
    ///
    /// @return whether an `OrdRejReason (103)` applies (reject reports)
    boolean hasOrdRejReason();

    /// Returns `OrdRejReason (103)` (0 if absent).
    ///
    /// @return `OrdRejReason (103)` (0 if absent)
    int ordRejReason();

    /// Returns whether a `ThrottleStatus (1609)` applies (Rule CAP-3).
    ///
    /// @return whether a `ThrottleStatus (1609)` applies
    boolean hasThrottleStatus();

    /// Returns the `ThrottleStatus (1609)` code.
    ///
    /// @return the `ThrottleStatus (1609)` code (0 if absent)
    int throttleStatus();

    /// Returns whether a `ThrottleInst (1685)` applies (Rule CAP-3).
    ///
    /// @return whether a `ThrottleInst (1685)` applies
    boolean hasThrottleInst();

    /// Returns the request's `ThrottleInst (1685)` code.
    ///
    /// @return the request's `ThrottleInst (1685)` code (0 if absent)
    int throttleInst();

    /// Returns whether a `MassStatusReqID (584)` applies (order-status reports answering a mass status
    /// request).
    ///
    /// @return whether a `MassStatusReqID (584)` applies (order-status reports answering a mass status
    ///         request)
    boolean hasMassStatusReqId();

    /// Returns `MassStatusReqID (584)` (empty if absent).
    ///
    /// @return `MassStatusReqID (584)` (empty if absent)
    CharSequence massStatusReqId();
}
