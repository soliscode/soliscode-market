package com.soliscode.market.audit;

/// Immutable value representing one side of a trade.
///
/// Each matching-layer fill event produces two TradeRecord instances:
/// one for the aggressor (incoming order) and one for the resting order.
/// The two records share the same fill price and fill quantity but have
/// different orderId values.
///
/// @param orderId unique order identifier
/// @param instrumentId instrument being traded
/// @param side `0`=Buy, `1`=Sell (SBE convention)
/// @param fillPrice fill price in fixed-point x 10,000
/// @param fillQuantity quantity filled in this event
/// @param cumulativeQuantity total quantity filled so far
/// @param leavesQuantity remaining open quantity
/// @param timestampNanos `System.nanoTime()` at audit capture
public record TradeRecord(
    long orderId,
    int instrumentId,
    int side,
    long fillPrice,
    long fillQuantity,
    long cumulativeQuantity,
    long leavesQuantity,
    long timestampNanos
) {}
