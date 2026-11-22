/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.fixp;

import java.util.List;
import java.util.Map;

/// One protocol's order-entry session as [FixpVsFixBenchmark] drives it: the same requests, the same
/// reading of the replies, whichever protocol carries them (Feature 042 PERF-2, design §11).
interface Lane extends AutoCloseable {

    /// What follows a ClOrdID in [#collect]'s key of the order's first fill.
    String FILL = "/fill";

    /// The outcome of an OrderMassCancelReport, followed by the number of orders it affected.
    String MASS_CANCEL = "mass-cancel";

    /// The protocol's name in the results.
    ///
    /// @return `FIX 4.4` or `FIXP/SBE`
    String protocol();

    /// Sends a limit order, Day.
    ///
    /// @param clOrdId its ClOrdID
    /// @param side `1` buy, `2` sell
    /// @param quantity its quantity
    /// @param price its price, a decimal
    void newOrder(String clOrdId, char side, long quantity, String price);

    /// Sends a cancel/replace of a limit order, Day.
    ///
    /// @param clOrdId its ClOrdID
    /// @param origClOrdId the order's ClOrdID
    /// @param side the order's side
    /// @param quantity the new quantity
    /// @param price the new price, a decimal
    void replace(String clOrdId, String origClOrdId, char side, long quantity, String price);

    /// Sends a cancel.
    ///
    /// @param clOrdId its ClOrdID
    /// @param origClOrdId the order's ClOrdID
    /// @param side the order's side
    void cancel(String clOrdId, String origClOrdId, char side);

    /// Sends a mass cancel of every order of the instrument, the session's own.
    ///
    /// @param clOrdId its ClOrdID
    void massCancel(String clOrdId);

    /// Adds the first reply received for each ClOrdID that `into` does not hold yet, and the first fill
    /// of each under the ClOrdID followed by [#FILL].
    ///
    /// @param into the first replies by ClOrdID
    void collect(Map<String, Reply> into);

    /// Examines the messages received since the last [#collect], then forgets every message received
    /// so far, keeping the errors found in them.
    void clear();

    /// What was received that no request of the benchmark should get: a session-level reject, a
    /// numbering error.
    ///
    /// @return them
    List<String> errors();

    @Override
    void close();

    /// The first reply to a request.
    ///
    /// @param nanos when the client read it, [System#nanoTime()], before decoding it
    /// @param outcome an ExecutionReport's ExecType, `cancel-reject` and its text, or [#MASS_CANCEL] and the
    ///     orders it affected (TotalAffectedOrders)
    record Reply(long nanos, String outcome) {
    }
}
