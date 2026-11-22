/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqTradePrintSink;

/// T-0307 (Feature 011 Rule MD-1, ADR 049): tells market data of each RFQ trade, once, live, on the
/// engine thread: the trade print and the last trade. Nothing of the quotes or the dealer is given
/// (MD-2). Only while the engine holds its lease, as its events are journaled: a standby prints
/// nothing.
///
/// A full channel drops the print and counts it; the trade stands, and every other consumer reads
/// it from the RFQ event journal.
///
/// Thread safety: NOT thread-safe. Single-threaded access from the RFQ engine thread.
public class RfqTradeReporter {

    private static final Logger LOG = LoggerFactory.getLogger(RfqTradeReporter.class);
    private static final long LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final RfqTradePrintSink sink;
    private final BooleanSupplier leaseHeld;
    private long dropped;
    private long lastDropLogNanos;

    /// Creates a reporter.
    ///
    /// @param sinkArg where prints go ([RfqTradePrintSink#NONE] where market data does not run)
    /// @param leaseHeldArg whether the engine holds its lease (`LeaseManager::isHeld`): prints only then
    public RfqTradeReporter(final RfqTradePrintSink sinkArg, final BooleanSupplier leaseHeldArg) {
        this.sink = sinkArg;
        this.leaseHeld = leaseHeldArg;
    }

    /// A reporter that prints nothing (tests, and processes without market data).
    ///
    /// @return the reporter
    public static RfqTradeReporter none() {
        return new RfqTradeReporter(RfqTradePrintSink.NONE, () -> true);
    }

    /// Reports a completed RFQ trade.
    ///
    /// @param instrumentId the instrument
    /// @param tradeId the RFQ trade id
    /// @param price the price (`PriceScale`)
    /// @param quantity the quantity
    /// @param requesterBought whether the requester bought (the print's aggressor side)
    /// @param transactTimeMs the venue time of the command that executed, epoch milliseconds
    public void reportTrade(final int instrumentId, final long tradeId, final long price, final long quantity,
                            final boolean requesterBought, final long transactTimeMs) {
        if (!leaseHeld.getAsBoolean()) {
            return;
        }
        if (!sink.offer(instrumentId, tradeId, price, quantity, requesterBought,
                TimeUnit.MILLISECONDS.toNanos(transactTimeMs))) {
            dropped++;
            long now = System.nanoTime();
            if (now - lastDropLogNanos >= LOG_INTERVAL_NANOS) {
                lastDropLogNanos = now;
                LOG.warn("RFQ trade print dropped (market-data channel full): instrument={} tradeId={}; {} dropped",
                        instrumentId, tradeId, dropped);
            }
        }
    }

    /// The prints dropped so far for want of room.
    ///
    /// @return the count
    public long dropped() {
        return dropped;
    }
}
