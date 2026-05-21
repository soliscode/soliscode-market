package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class RfqTimerStateTrackerTest {

    private static final class CapturingTransport implements Transport<RfqCommand, RfqEvent> {
        final List<RfqCommand> sent = new ArrayList<>();
        @Override public boolean send(final RfqCommand cmd) { sent.add(cmd); return true; }
        @Override public RfqEvent poll() { return null; }
        @Override public int drain(final @NonNull Consumer<RfqEvent> h, final int limit) { return 0; }
        @Override public void close() {}
    }

    @Test
    void flushToSequencer_isNoOp_whenNoPendingTimers() {
        CapturingTransport transport = new CapturingTransport();
        RfqTimerStateTracker tracker = new RfqTimerStateTracker();

        tracker.flushToSequencer(transport);

        assertThat(transport.sent).isEmpty();
    }

    @Test
    void recordFiredPending_thenFlush_sendsTimerCommand() {
        CapturingTransport transport = new CapturingTransport();
        RfqTimerStateTracker tracker = new RfqTimerStateTracker();

        tracker.recordFiredPending(10L, 0L, 1);
        tracker.flushToSequencer(transport);

        assertThat(transport.sent).hasSize(1);
        RfqCommand cmd = transport.sent.get(0);
        assertThat(cmd.commandType()).isEqualTo(5); // TIMER_EXPIRY
        assertThat(cmd.rfqId()).isEqualTo(10L);
        assertThat(cmd.timerType()).isEqualTo(1);
    }

    @Test
    void flush_sendsAllPendingTimers_inRecordedOrder() {
        CapturingTransport transport = new CapturingTransport();
        RfqTimerStateTracker tracker = new RfqTimerStateTracker();

        tracker.recordFiredPending(1L, 0L, 1);
        tracker.recordFiredPending(2L, 5L, 2);
        tracker.recordFiredPending(3L, 0L, 3);
        tracker.flushToSequencer(transport);

        assertThat(transport.sent).hasSize(3);
        assertThat(transport.sent.get(0).rfqId()).isEqualTo(1L);
        assertThat(transport.sent.get(1).rfqId()).isEqualTo(2L);
        assertThat(transport.sent.get(1).quoteId()).isEqualTo(5L);
        assertThat(transport.sent.get(2).rfqId()).isEqualTo(3L);
    }

    @Test
    void flush_clearsPendingList_soDoubleFlushSendsNothing() {
        CapturingTransport transport = new CapturingTransport();
        RfqTimerStateTracker tracker = new RfqTimerStateTracker();

        tracker.recordFiredPending(7L, 0L, 4);
        tracker.flushToSequencer(transport);
        transport.sent.clear();

        tracker.flushToSequencer(transport); // second flush

        assertThat(transport.sent).isEmpty();
    }
}
