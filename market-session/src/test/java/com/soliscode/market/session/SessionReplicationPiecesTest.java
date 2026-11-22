/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.session.fixoe.OeArtioFixFramer;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0269 (ADR 043) — the session layer's parts of the order-entry session replication: the order
/// context as the journal carries it, the orders a spare keeps until their participants send them
/// again, the `PossResend` flag, and the `ExecID` an event gives its report.
final class SessionReplicationPiecesTest {

    @Test
    void anOrderContextCrossesTheJournalUnchanged() {
        OrderContext immutable = new OrderContext(7L << 48 | 42L, "C-1", 3, 7, 2, 2, 6, 1_230_000L, 500L, 100L, 10L,
                11, 12, 1_800_000_000_000L, 99L, "20261231", 1_200_000L, (byte) 1, 2, 1_300_000L, 5);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", "ACC-9", "TESTOE1");
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[OrderContextCodec.MAX_LENGTH + 16]);

        int length = OrderContextCodec.encode(ctx, buffer, 16);
        MutableOrderContext copy = OrderContextCodec.decode(buffer, 16);

        assertThat(length).isPositive().isLessThanOrEqualTo(OrderContextCodec.MAX_LENGTH);
        assertThat(copy.orderId()).isEqualTo(ctx.orderId());
        assertThat(copy.clOrdId()).isEqualTo("C-1");
        assertThat(copy.instrumentId()).isEqualTo(3);
        assertThat(copy.sessionId()).isEqualTo(7);
        assertThat(copy.side()).isEqualTo(2);
        assertThat(copy.timeInForce()).isEqualTo(6);
        assertThat(copy.price()).isEqualTo(1_230_000L);
        assertThat(copy.quantity()).isEqualTo(500L);
        assertThat(copy.leavesQty()).isEqualTo(500L);
        assertThat(copy.displayQuantity()).isEqualTo(100L);
        assertThat(copy.minQuantity()).isEqualTo(10L);
        assertThat(copy.accountId()).isEqualTo(11);
        assertThat(copy.firmId()).isEqualTo(12);
        assertThat(copy.gtdExpireAt()).isEqualTo(1_800_000_000_000L);
        assertThat(copy.expireDate()).isEqualTo("20261231");
        assertThat(copy.stopPx()).isEqualTo(1_200_000L);
        assertThat(copy.pegType()).isEqualTo((byte) 1);
        assertThat(copy.pegOffset()).isEqualTo(2);
        assertThat(copy.pegLimitPrice()).isEqualTo(1_300_000L);
        assertThat(copy.execInst()).isEqualTo(5);
        assertThat(copy.symbol()).isEqualTo("AAPL");
        assertThat(copy.account()).isEqualTo("ACC-9");
        assertThat(copy.senderCompID()).isEqualTo("TESTOE1");
    }

    @Test
    void anOrphanIsKeptUntilItsParticipantSendsItAgain() {
        OrphanOrders orphans = new OrphanOrders(Map.of(7, "TESTOE1")::get);
        long orderId = 7L << 48 | 5L;

        assertThat(orphans.offer(event(orderId, "C-5", 0, 1L << 48 | 10L), false, true)).as("kept").isTrue();
        assertThat(orphans.offer(event(orderId, "", 2, 1L << 48 | 11L), false, true)).as("its fill kept").isTrue();
        assertThat(orphans.offer(event(9L, "", 0, 1L << 48 | 12L), true, true)).as("an order with a context")
            .isFalse();
        assertThat(orphans.offer(event(10L, "", 0, 1L << 48 | 13L), false, false)).as("not the predecessor's")
            .isFalse();

        assertThat(orphans.find("TESTOE2", "C-5")).as("another participant's ClOrdID").isEqualTo(-1L);
        assertThat(orphans.find("TESTOE1", "C-5")).isEqualTo(orderId);
        orphans.claim(orderId);
        List<MatchingEvent> released = orphans.takeReleased();
        assertThat(released).extracting(MatchingEvent::streamEventId).containsExactly(1L << 48 | 10L, 1L << 48 | 11L);
        assertThat(orphans.takeReleased()).isEmpty();
        assertThat(orphans.offer(event(orderId, "", 2, 1L << 48 | 14L), true, true)).as("claimed: reported")
            .isFalse();

        orphans.applied("R-1");
        assertThat(orphans.wasApplied("R-1")).isTrue();
        assertThat(orphans.wasApplied("R-2")).isFalse();
    }

    @Test
    void aPossibleResendIsMarkedPossResend() {
        OeArtioFixFramer framer = new OeArtioFixFramer(4096);
        byte[] body = "35=8\u000117=1\u0001".getBytes(StandardCharsets.US_ASCII);
        byte[] sender = "TESTMARKET".getBytes(StandardCharsets.US_ASCII);
        byte[] target = "TESTOE1".getBytes(StandardCharsets.US_ASCII);

        framer.possResend(true);
        String marked = frame(framer, body, sender, target);
        framer.possResend(false);
        String plain = frame(framer, body, sender, target);

        assertThat(marked).contains("\u000152=").contains("\u000197=Y\u0001");
        assertThat(plain).doesNotContain("97=");
    }

    @Test
    void anEventOfTheClusterGivesItsReportItsOwnExecId() {
        ExecIdGenerator counter = new ExecIdGenerator(1_000L);
        MatchingEvent fromCluster = event(1L, "", 2, 2L << 48 | 77L);
        MatchingEvent elsewhere = event(1L, "", 2, 0L);

        String first = ArtioExecutionReportBuilder.derivedExecId(fromCluster, counter);
        String again = ArtioExecutionReportBuilder.derivedExecId(fromCluster, counter);

        assertThat(first).isEqualTo(again).isEqualTo(Long.toString(1L << 62 | 2L << 48 | 77L));
        assertThat(ArtioExecutionReportBuilder.derivedExecId(elsewhere, counter)).isEqualTo("1001");
    }

    private static String frame(final OeArtioFixFramer framer, final byte[] body, final byte[] sender,
            final byte[] target) {
        framer.frame(body, 0, body.length, sender, 0, sender.length, target, 0, target.length, 3, 0L);
        byte[] out = new byte[framer.frameLength()];
        framer.buffer().getBytes(framer.frameOffset(), out);
        return new String(out, StandardCharsets.US_ASCII);
    }

    private static MatchingEvent event(final long orderId, final String clOrdId, final int execType,
            final long streamEventId) {
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return orderId; }
            @Override public int execType() { return execType; }
            @Override public long fillPrice() { return 0; }
            @Override public long fillQuantity() { return 0; }
            @Override public long leavesQuantity() { return 0; }
            @Override public long cumulativeQuantity() { return 0; }
            @Override public long eventSeqNo() { return 0; }
            @Override public long receiptTimestampNs() { return 0; }
            @Override public long executionTimestampNs() { return 0; }
            @Override public String clOrdId() { return clOrdId; }
            @Override public long streamEventId() { return streamEventId; }
        };
    }
}
