package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;
import com.soliscode.market.marketdata.fixmd.plugins.fix44standard.Fix44StandardPlugin;

import quickfix.Message;
import quickfix.SessionID;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Verifies `MdFixWriter` drives the QFJ + `PreEncodedRawBody*Message` path
/// introduced by sub-scope E (per `substrate-refactor-design.md §3`): routes by
/// [FrameSlot#msgType], assembles the body with `262=<mdReqId><SOH>` spliced at
/// the offset, hands the typed message to an [MdFixMessageSink], and transitions
/// the subscription to `ACTIVE` after the initial snapshot.
final class MdFixWriterTest {

    private static final byte SOH = 0x01;

    private static final Session SUBSCRIBER =
            new Session("CLIENT-A", "MARKET", 1, SessionType.MARKET_DATA, Set.of(),
                    false, false, 0L, 0L);

    private MdFixPluginRegistry registry;
    private CapturingSink sink;
    private MdFixMetrics metrics;
    private MdFixWriter writer;
    private FrameSlotPool slotPool;

    @BeforeEach
    void setUp() {
        registry = mock(MdFixPluginRegistry.class);
        final Fix44StandardPlugin plugin = new Fix44StandardPlugin();
        when(registry.pluginAtIndex(0)).thenReturn(plugin);
        sink = new CapturingSink();
        metrics = new MdFixMetrics(new SimpleMeterRegistry());
        slotPool = new FrameSlotPool(4, 1024);
        writer = new MdFixWriter(
                0, 8, slotPool, registry, sink,
                metrics.missedFramesCounter("fix.4.4.standard", 1),
                /*bodyBufferCapacity=*/ 1024);
    }

    @Test
    void incrementalRefreshSlotSendsSplicedIncrementalRefreshMessage() {
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=X" + (char) SOH + "83=42" + (char) SOH
                + "55=INST" + (char) SOH + "268=0" + (char) SOH);
        final FrameSlot slot = slotPool.acquire();
        assertThat(slot).isNotNull();
        slot.populate(subscription, body, 0, body.length, false, 0,
                /*spliceOffset=*/ 5, FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH, 42L);

        writer.processSlot(slot);

        assertThat(sink.messages).hasSize(1);
        final String wire = sink.messages.get(0);
        assertThat(wire).contains("35=X");
        assertThat(wire).contains("262=MD");
        assertThat(wire).contains("83=42");
        assertThat(wire).contains("55=INST");
        assertThat(sink.sessionIds.get(0).getBeginString()).isEqualTo("FIX.4.4");
        assertThat(sink.sessionIds.get(0).getSenderCompID()).isEqualTo("MARKET");
        assertThat(sink.sessionIds.get(0).getTargetCompID()).isEqualTo("CLIENT-A");
        assertThat(subscription.stateHolder().state()).isEqualTo(SessionState.PENDING_SNAPSHOT);
    }

    @Test
    void snapshotSlotSendsSplicedSnapshotMessage() {
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=W" + (char) SOH + "83=100" + (char) SOH
                + "55=INST" + (char) SOH + "268=0" + (char) SOH);
        final FrameSlot slot = slotPool.acquire();
        assertThat(slot).isNotNull();
        slot.populate(subscription, body, 0, body.length, true, 0,
                /*spliceOffset=*/ 5, FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH, 100L);

        writer.processSlot(slot);

        assertThat(sink.messages).hasSize(1);
        final String wire = sink.messages.get(0);
        assertThat(wire).contains("35=W");
        assertThat(wire).contains("262=MD");
    }

    @Test
    void initialSnapshotFlipsStateToActive() {
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=W" + (char) SOH + "55=INST" + (char) SOH + "268=0" + (char) SOH);
        final FrameSlot slot = slotPool.acquire();
        assertThat(slot).isNotNull();
        slot.populate(subscription, body, 0, body.length, /*initialSnapshot=*/ true, 0,
                5, FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH, 0L);

        writer.processSlot(slot);

        assertThat(subscription.stateHolder().state()).isEqualTo(SessionState.ACTIVE);
    }

    @Test
    void sub7OrderingSnapshotBeforeDeltas() {
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] snapshotBody = ascii("35=W" + (char) SOH + "55=INST" + (char) SOH + "268=0" + (char) SOH);
        final byte[] deltaBody1 = ascii("35=X" + (char) SOH + "83=1" + (char) SOH
                + "55=INST" + (char) SOH + "268=0" + (char) SOH);
        final byte[] deltaBody2 = ascii("35=X" + (char) SOH + "83=2" + (char) SOH
                + "55=INST" + (char) SOH + "268=0" + (char) SOH);

        final FrameSlot snapshotSlot = slotPool.acquire();
        assertThat(snapshotSlot).isNotNull();
        snapshotSlot.populate(subscription, snapshotBody, 0, snapshotBody.length, true, 0,
                5, FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH, 0L);
        final FrameSlot deltaSlot1 = slotPool.acquire();
        assertThat(deltaSlot1).isNotNull();
        deltaSlot1.populate(subscription, deltaBody1, 0, deltaBody1.length, false, 0,
                5, FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH, 1L);
        final FrameSlot deltaSlot2 = slotPool.acquire();
        assertThat(deltaSlot2).isNotNull();
        deltaSlot2.populate(subscription, deltaBody2, 0, deltaBody2.length, false, 0,
                5, FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH, 2L);

        assertThat(writer.offer(snapshotSlot)).isTrue();
        assertThat(writer.offer(deltaSlot1)).isTrue();
        assertThat(writer.offer(deltaSlot2)).isTrue();

        writer.start();
        try {
            final long deadline = System.nanoTime() + 2_000_000_000L;
            while (sink.messages.size() < 3 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
        } finally {
            writer.stop();
        }

        assertThat(sink.messages).hasSize(3);
        assertThat(sink.messages.get(0)).contains("35=W");
        assertThat(sink.messages.get(1)).contains("35=X");
        assertThat(sink.messages.get(1)).contains("83=1");
        assertThat(sink.messages.get(2)).contains("35=X");
        assertThat(sink.messages.get(2)).contains("83=2");
        assertThat(subscription.stateHolder().state()).isEqualTo(SessionState.ACTIVE);
    }

    @Test
    void overflowIncrementsMissedFramesAndReleasesSlot() {
        final FrameSlotPool wideSlotPool = new FrameSlotPool(64, 1024);
        final MdFixWriter narrowWriter = new MdFixWriter(
                0, 4, wideSlotPool, registry, sink,
                metrics.missedFramesCounter("fix.4.4.standard", 1),
                1024);

        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=X" + (char) SOH + "268=0" + (char) SOH);
        int accepted = 0;
        FrameSlot rejectedSlot = null;
        for (int i = 0; i < 32; i++) {
            final FrameSlot s = wideSlotPool.acquire();
            assertThat(s).isNotNull();
            s.populate(subscription, body, 0, body.length, false, 0,
                    5, FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH, i);
            if (narrowWriter.offer(s)) {
                accepted++;
            } else {
                rejectedSlot = s;
                break;
            }
        }

        assertThat(accepted).isPositive();
        assertThat(rejectedSlot).isNotNull();
        assertThat(wideSlotPool.inUseCount()).isEqualTo(accepted);
        assertThat(metrics.missedFramesCounter("fix.4.4.standard", 1).count()).isEqualTo(1.0);
    }

    @Test
    void zeroLengthBodySuppressesSendAndStateTransition() {
        final SubscriberSnapshot subscription = newSubscription();
        final FrameSlot slot = slotPool.acquire();
        assertThat(slot).isNotNull();
        slot.populate(subscription, new byte[] { }, 0, 0, true, 0,
                -1, FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH, 0L);

        writer.processSlot(slot);

        assertThat(sink.messages).isEmpty();
        assertThat(subscription.stateHolder().state()).isEqualTo(SessionState.PENDING_SNAPSHOT);
    }

    @Test
    void unknownMsgTypeDropsSlotWithoutSending() {
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=Z" + (char) SOH + "something" + (char) SOH);
        final FrameSlot slot = slotPool.acquire();
        assertThat(slot).isNotNull();
        slot.populate(subscription, body, 0, body.length, false, 0,
                5, /*msgType=*/ (byte) 'Z', 0L);

        writer.processSlot(slot);

        assertThat(sink.messages).isEmpty();
    }

    @Test
    void mdReqIdAppearsAtSpliceOffsetWhenSpliceIsZeroBytesAfterPrefix() {
        final SubscriberSnapshot subscription = newSubscription();
        // Body: "35=X<SOH>83=99<SOH>" — splice at offset 5 (after `35=X<SOH>`).
        final byte[] body = ascii("35=X" + (char) SOH + "83=99" + (char) SOH);
        final FrameSlot slot = slotPool.acquire();
        assertThat(slot).isNotNull();
        slot.populate(subscription, body, 0, body.length, false, 0,
                5, FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH, 99L);

        writer.processSlot(slot);

        assertThat(sink.messages).hasSize(1);
        final String wire = sink.messages.get(0);
        // Body field order in the QFJ-serialised output: 262=MD<SOH>83=99<SOH>
        final int idx262 = wire.indexOf("262=MD");
        final int idx83 = wire.indexOf("83=99");
        assertThat(idx262).isPositive();
        assertThat(idx83).isGreaterThan(idx262);
    }

    private SubscriberSnapshot newSubscription() {
        return new SubscriberSnapshot(
                SUBSCRIBER, 0,
                new SessionStateHolder(SessionState.PENDING_SNAPSHOT),
                null, ascii("MD"), 1L);
    }

    private static byte[] ascii(final String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static final class CapturingSink implements MdFixMessageSink {
        // Wire strings are snapshotted at send-time. The writer reuses a single
        // PreEncodedRawBody*Message instance per type across calls — capturing
        // a reference to `message` would yield the same (latest) wire string for
        // every entry.
        private final List<String> messages = new ArrayList<>();
        private final List<SessionID> sessionIds = new ArrayList<>();

        @Override
        public void send(final Message message, final SessionID sessionId) {
            messages.add(message.toString());
            sessionIds.add(sessionId);
        }
    }
}
