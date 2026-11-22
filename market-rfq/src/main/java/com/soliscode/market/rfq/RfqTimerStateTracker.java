/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;

/// In standby role: records timers as FIRED_PENDING when they fire locally.
/// On lease acquisition, submits all FIRED_PENDING timer commands to the
/// RFQ sequencer before resuming log tailing.
///
/// Provides idempotency via the `RfqProcessor` state machine: if the
/// previous primary had already submitted the synthetic command, the duplicate
/// is rejected because the RFQ is already in a terminal or later state.
///
/// Thread safety: T13 (rfq-timer) writes via `recordFiredPending()`;
/// T12 (rfq-consumer) reads via `flushToSequencer()`. The volatile
/// `flushing` flag establishes happens-before between the two threads.
public class RfqTimerStateTracker {

    private final List<PendingTimer> firedPending = new ArrayList<>();
    private volatile boolean flushing;

    /// Creates a new tracker with an empty pending list.
    public RfqTimerStateTracker() {}

    /// Called by T13 (rfq-timer thread) in standby role.
    ///
    /// @param rfqId the RFQ identifier
    /// @param quoteId the quote identifier (0 if not applicable)
    /// @param timerType the timer type code
    public void recordFiredPending(final long rfqId, final long quoteId, final int timerType) {
        assert !flushing : "recordFiredPending called after flush began";
        firedPending.add(new PendingTimer(rfqId, quoteId, timerType));
    }

    /// Called by T12 (rfq-consumer thread) on lease acquisition.
    /// Sets the flushing flag (volatile write) to establish happens-before
    /// with T13 writes, then drains all pending timers to the sequencer.
    ///
    /// @param transport the sequencer transport to submit commands to
    public void flushToSequencer(final Transport<RfqCommand, RfqEvent> transport) {
        flushing = true; // volatile write: all T13 writes to firedPending are now visible
        for (final PendingTimer pending : firedPending) {
            SyntheticTimerCommand cmd = new SyntheticTimerCommand(
                pending.rfqId(), pending.quoteId(), pending.timerType());
            transport.send(cmd);
        }
        firedPending.clear();
    }

    private record PendingTimer(long rfqId, long quoteId, int timerType) {}

    /// Synthetic RfqCommand for timer flush.
    private record SyntheticTimerCommand(
            long rfqId,
            long quoteId,
            int timerType) implements RfqCommand {

        @Override public int commandType()  { return 5; /* TIMER_EXPIRY */ }
        @Override public int sessionId()    { return 0; }
        @Override public int side()         { return 0; }
        @Override public int quoteType()    { return 0; }
        @Override public int instrumentId() { return 0; }
        @Override public long bidPrice()    { return 0; }
        @Override public long askPrice()    { return 0; }
        @Override public long bidQuantity() { return 0; }
        @Override public long askQuantity() { return 0; }
        @Override public long quantity()    { return 0; }
    }
}
