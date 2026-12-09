/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.api.VenueCommandIds;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.rfq.RfqTradeReporter;

/// T-0617 (ADR 067, sections 2 and 3): a gateway's response poller's reader of RFQ's output ([RfqOutput]), polled
/// on the poller's thread. **A position is a record number.** It reads from the output's first record; the poller's
/// start splits that one pass at its reported position ([#start]). What one poll of the output gives is held in a
/// small queue between the output's handler and the poller's one-event [#poll]; nothing more is held.
///
/// While the start catches up, [#poll] waits for the next record until the output has been read to its end (or
/// refuses the start, past the time-out or on the reader's failure); then it returns `null`, and from there on
/// never waits.
///
/// On gateway 1, where market data runs in this process, it prints each RFQ trade once, from its requester's
/// `TRADE_EXECUTED` leg (the first of a trade's two), once it has caught up: a print made while catching up would
/// print the past again.
///
/// Thread safety: one thread at a time: the start's, then the poller's.
final class RfqOutputEvents implements RfqEventReader {

    private static final Logger LOG = LoggerFactory.getLogger(RfqOutputEvents.class);
    private static final long IDLE_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    /// What the reader reads: [RfqOutput], or a test's.
    interface Source extends AutoCloseable {
        /// Starts reading, driven by [#poll].
        void startPolled();

        /// Reads what is there, giving each event to the reader's [RfqOutputEvents#onEvent].
        ///
        /// @return the work done
        int poll();

        /// Whether the output has once been read to its end.
        ///
        /// @return whether it has
        boolean caughtUp();

        /// The first incarnation of the log whose recording is read, once a record of any kind has been read: a
        /// recording of control records only names its log too (Codex's branch review). 0 before.
        ///
        /// @return the incarnation, or 0
        default long firstIncarnation() {
            return 0L;
        }

        /// Why the reading stopped, if it has.
        ///
        /// @return the reason, or `null`
        @Nullable String failure();

        @Override
        void close();
    }

    private final RfqGatewayDir dir;
    private final RfqTradeReporter prints;
    private final long timeoutNanos;
    private final ArrayDeque<RfqEvent> events = new ArrayDeque<>();
    private @Nullable Source source;
    private long position;
    private long startPosition;
    /// The first incarnation of RFQ's log, met at its output's first record; 0 before.
    private long firstIncarnation;
    /// The last trade printed (or passed over while catching up): trade ids only.
    private long lastPrinted;
    /// Whether [#poll] has returned `null` once the output was read to its end: it no longer waits.
    private boolean caughtUp;
    /// The highest record number met: the start is not over before it reaches the reported position.
    private long lastSeen;
    private long deadline;
    private boolean failureLogged;
    /// T-0617 (ADR 067, section 6): this gateway's producer, whose venue command ids in RFQ's output are taken up.
    private int producer;
    /// The highest count of the producer's ids met in `VENUE_COMMAND_TAKEN` records.
    private long highestVenueCount;
    /// Told the highest count once the start has read RFQ's output to its end; `null` once told, or for none.
    private @Nullable LongConsumer takeUp;

    /// Creates the reader; it reads nothing until [#start].
    ///
    /// @param dirArg the gateway's RFQ directory, its reported position
    /// @param printsArg where RFQ trades are printed; [RfqTradeReporter#none] where this gateway prints none
    /// @param timeoutNanosArg how long the start waits for the output to be read to its end
    RfqOutputEvents(final RfqGatewayDir dirArg, final RfqTradeReporter printsArg, final long timeoutNanosArg) {
        this.dir = dirArg;
        this.prints = printsArg;
        this.timeoutNanos = timeoutNanosArg;
    }

    /// T-0617 (ADR 067, section 6): the take-up of the venue command ids RFQ took from this gateway's producer: once
    /// the start has read RFQ's output to its end, `takeUpArg` is told the highest count of the producer's ids in
    /// its `VENUE_COMMAND_TAKEN` records (0 for none). Set before [#start].
    ///
    /// @param producerArg the gateway's producer
    /// @param takeUpArg told the highest count, once
    void takeUpVenueIds(final int producerArg, final LongConsumer takeUpArg) {
        this.producer = producerArg;
        this.takeUp = takeUpArg;
    }

    /// The reader of RFQ's cluster's output.
    ///
    /// @param settings RFQ's cluster's members, as one source, and the reader's endpoints
    /// @param reader the reader its events go to
    /// @return the source
    static Source outputOf(final OutputFollower.Settings settings, final RfqOutputEvents reader) {
        RfqOutput output = new RfqOutput(settings, OutputFollower.Rules.FROM_THE_FIRST, reader::onEvent,
                "rfq-output-poller");
        return new Source() {
            @Override
            public void startPolled() {
                output.startPolled();
            }

            @Override
            public int poll() {
                return output.poll();
            }

            @Override
            public boolean caughtUp() {
                return output.caughtUp();
            }

            @Override
            public long firstIncarnation() {
                Place place = output.place();
                return place == null ? 0L : place.firstIncarnation();
            }

            @Override
            public @Nullable String failure() {
                return output.failure();
            }

            @Override
            public void close() {
                output.close();
            }
        };
    }

    /// The settings of a gateway's reader of RFQ's cluster.
    ///
    /// @param cluster RFQ's cluster
    /// @param aeronDirectory the gateway's media driver
    /// @return the settings
    static OutputFollower.Settings settings(final RfqClusterSettings cluster, final String aeronDirectory) {
        return RfqOutput.settings(cluster.hosts(), cluster.basePort(), aeronDirectory, cluster.replayEndpoint(),
                cluster.host() + ":0", cluster.host() + ":0");
    }

    /// Starts reading from the output's first record, and waits for its first record (or its end, when it holds
    /// none) to know RFQ's log.
    ///
    /// @param sourceArg the output
    /// @return where the poller's start splits the pass: the reported position when it is of this log, else 0
    /// @throws IllegalStateException if the reader fails, or does not reach the first record in time
    long start(final Source sourceArg) {
        this.source = sourceArg;
        this.deadline = System.nanoTime() + timeoutNanos;
        sourceArg.startPolled();
        while (events.isEmpty() && !sourceArg.caughtUp()) {
            turn(sourceArg);
        }
        // Codex's branch review: a follower whose recording holds control records only still names RFQ's log; and
        // a gateway that reported a position waits for a record of the log rather than take the output as empty.
        while (firstIncarnation == 0L && sourceArg.firstIncarnation() == 0L && dir.holdsLog()) {
            turn(sourceArg);
        }
        if (firstIncarnation == 0L && sourceArg.firstIncarnation() != 0L) {
            firstIncarnation = sourceArg.firstIncarnation();
        }
        startPosition = dir.startPosition(firstIncarnation);
        LOG.info("RFQ gateway: RFQ's output read from its first record; delivered after record {}", startPosition);
        return startPosition;
    }

    /// Where the poller's start splits the pass, as [#start] found it.
    ///
    /// @return the reported position of this log, or 0
    long startPosition() {
        return startPosition;
    }

    /// The output's handler: one event, kept for [#poll]; the log met at the first, and a trade's print.
    ///
    /// @param place the record's identity
    /// @param event the event, stamped with its record's number and log incarnation
    void onEvent(final Place place, final RfqEvent event) {
        if (firstIncarnation == 0L) {
            firstIncarnation = place.firstIncarnation();
            dir.logIs(firstIncarnation);
        }
        events.add(event);
        lastSeen = Math.max(lastSeen, event.recordNumber());
        if (event.eventType() == RfqEvent.VENUE_COMMAND_TAKEN
                && VenueCommandIds.producer(event.tradeId()) == producer) {
            highestVenueCount = Math.max(highestVenueCount, VenueCommandIds.count(event.tradeId()));
        }
        if (event.eventType() == RfqEvent.TRADE_EXECUTED && event.tradeId() > lastPrinted) {
            // The requester's leg comes first; the print is once a trade, as the engine printed it. Nothing the
            // start reads is printed: it was printed before, or is the venue's before this gateway.
            lastPrinted = event.tradeId();
            if (caughtUp) {
                prints.reportTrade(event.instrumentId(), event.tradeId(), event.price(), event.quantity(),
                        event.side() == 0, event.transactTimeMs());
            }
        }
    }

    @Override
    public @Nullable RfqEvent poll() {
        Source s = source;
        if (s == null) {
            return null;
        }
        RfqEvent event = events.poll();
        if (event == null) {
            event = caughtUp ? next(s) : awaitNext(s);
        }
        if (event != null) {
            position = event.recordNumber();
        }
        return event;
    }

    /// Live: what one poll of the output gives.
    private @Nullable RfqEvent next(final Source s) {
        s.poll();
        if (!failureLogged && s.failure() != null) {
            failureLogged = true;
            LOG.error("RFQ gateway: RFQ's output is no longer read: {}", s.failure());
        }
        return events.poll();
    }

    /// At the start: the next record, waited for until the output has been read to its end, and at least to the
    /// reported position: a follower whose recording ends before it is behind the record this gateway reported, and
    /// the records up to it are taken in, never delivered again (ADR 067, section 2, as built).
    private @Nullable RfqEvent awaitNext(final Source s) {
        while (events.isEmpty()) {
            if (s.caughtUp() && (startPosition == RfqGatewayDir.TO_THE_END || lastSeen >= startPosition)) {
                caughtUp = true;
                LongConsumer told = takeUp;
                takeUp = null;
                if (told != null) {
                    told.accept(highestVenueCount);
                }
                return null;
            }
            turn(s);
        }
        return events.poll();
    }

    /// One poll of the output at the start, refusing the start on a failure or past the time-out.
    private void turn(final Source s) {
        int work = s.poll();
        String failure = s.failure();
        if (failure != null) {
            throw new IllegalStateException("RFQ's output was not read: " + failure);
        }
        if (System.nanoTime() - deadline > 0) {
            throw new IllegalStateException(lastSeen < startPosition && startPosition != RfqGatewayDir.TO_THE_END
                    ? "RFQ's output was read to record " + lastSeen + " in time, not to record " + startPosition
                    + ", the last this gateway reported"
                    : "RFQ's output was not read to its end in time");
        }
        if (work == 0 && events.isEmpty()) {
            LockSupport.parkNanos(IDLE_NANOS);
        }
    }

    @Override
    public long position() {
        return position;
    }

    /// Keeps the poller's reported position.
    ///
    /// @param reported the record number
    void reported(final long reported) {
        dir.reported(reported);
    }

    @Override
    public void close() {
        Source s = source;
        if (s != null) {
            s.close();
        }
        dir.close();
    }
}
