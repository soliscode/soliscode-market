/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.function.Function;

import org.agrona.CloseHelper;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.session.RfqDropCopy;
import com.soliscode.market.session.RfqIds;
import com.soliscode.market.session.RfqTradeIds;

/// T-0617 (ADR 067, section 9): the drop-copy role's reader of RFQ's recorded output, beside its reader of the
/// matching shards ([DropCopyRoleReader]), on a thread of its own. As the matching reader, it keeps no place: each
/// start reads RFQ's output in one pass from its first record. It takes in the context records (each participant's
/// CompID, the clients' ids: [RfqIds]), pairs a trade's two `TRADE_EXECUTED` legs by trade id (the requester's is
/// written first), and hands the pair to drop copy as a gateway does ([RfqDropCopy]: report id `R` and the trade
/// id, each side's ids as its ExecutionReport states them, each side's firm from its CompID); drop copy keeps it
/// only if one of its firms is the partition's.
///
/// Thread safety: the output's handler on the reader's thread; [#caughtUp] and [#reset] from any thread.
public final class DropCopyRfqReader implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(DropCopyRfqReader.class);

    /// What the reader reads: [RfqOutput] on its own thread, or a test's.
    interface Source extends AutoCloseable {
        /// Starts reading on a thread of its own.
        void start();

        /// Whether the output has once been read to its end.
        ///
        /// @return whether it has
        boolean caughtUp();

        @Override
        void close();
    }

    private final RfqIds ids = new RfqIds(RfqIds.REMEMBERED_RFQS);
    private final RfqDropCopy reports;
    private final Source source;
    private final @Nullable AutoCloseable driver;
    /// A reset asked for, done on the reader's thread before its next record.
    private volatile boolean resetAsked;
    /// The requester's leg of a trade whose dealer's leg is not read yet; the reader's thread only.
    private @Nullable RfqEvent waiting;

    /// Creates the reader; it reads nothing until [#start].
    ///
    /// @param sourceOf the output, given the reader's handler
    /// @param reportsArg drop copy's reports of RFQ trades
    /// @param driverArg the reader's own media driver, closed with it, or `null`
    DropCopyRfqReader(final Function<RfqOutput.Handler, Source> sourceOf, final RfqDropCopy reportsArg,
            final @Nullable AutoCloseable driverArg) {
        this.reports = reportsArg;
        this.driver = driverArg;
        this.source = sourceOf.apply(this::onEvent);
    }

    /// The reader of RFQ's cluster's output, from its first record.
    ///
    /// @param settings RFQ's cluster, as one source, and the reader's endpoints
    /// @param reportsArg drop copy's reports of RFQ trades
    /// @param driverArg the reader's own media driver, closed with it, or `null`
    /// @return the reader
    static DropCopyRfqReader of(final OutputFollower.Settings settings, final RfqDropCopy reportsArg,
            final @Nullable AutoCloseable driverArg) {
        return new DropCopyRfqReader(handler -> outputOf(new RfqOutput(settings, OutputFollower.Rules.FROM_THE_FIRST,
                handler, "drop-copy-rfq-output")), reportsArg, driverArg);
    }

    /// The reader of a process given no RFQ cluster (no `market.rfq.output.hosts`): it reads nothing and is caught
    /// up from the start.
    ///
    /// @param reportsArg drop copy's reports of RFQ trades, never told of one
    /// @return the reader
    static DropCopyRfqReader none(final RfqDropCopy reportsArg) {
        return new DropCopyRfqReader(handler -> new Source() {
            @Override
            public void start() {
                LOG.info("Drop copy: no RFQ cluster given (market.rfq.output.hosts): RFQ's output is not read");
            }

            @Override
            public boolean caughtUp() {
                return true;
            }

            @Override
            public void close() {
                // nothing read
            }
        }, reportsArg, null);
    }

    /// [RfqOutput] as the reader's source.
    ///
    /// @param output the output
    /// @return the source
    static Source outputOf(final RfqOutput output) {
        return new Source() {
            @Override
            public void start() {
                output.start();
                LOG.info("Drop copy: reading RFQ's output from its first record");
            }

            @Override
            public boolean caughtUp() {
                return output.caughtUp();
            }

            @Override
            public void close() {
                output.close();
            }
        };
    }

    /// Starts reading.
    public void start() {
        source.start();
    }

    /// Whether RFQ's output has been read to its end since the start.
    ///
    /// @return `true` once caught up
    public boolean caughtUp() {
        return source.caughtUp();
    }

    /// A test venue's reset: the leg waiting for its partner is let go of, before the next record is read.
    public void reset() {
        resetAsked = true;
    }

    /// One record of RFQ's output, on the reader's thread.
    ///
    /// @param place the record's identity
    /// @param event the event
    void onEvent(final Place place, final RfqEvent event) {
        if (resetAsked) {
            resetAsked = false;
            waiting = null;
        }
        ids.onJournaled(event);
        if (event.eventType() != RfqEvent.TRADE_EXECUTED) {
            return;
        }
        RfqEvent first = waiting;
        if (first == null || first.tradeId() != event.tradeId()) {
            if (first != null) {
                LOG.warn("Drop copy: RFQ trade {} of RFQ {}: one leg only in RFQ's output; not reported",
                        first.tradeId(), first.rfqId());
            }
            waiting = event;
            return;
        }
        waiting = null;
        reports.onTrade(RfqTradeIds.trade(ids, first, event));
    }

    @Override
    public void close() {
        source.close();
        CloseHelper.quietClose(driver);
    }
}
