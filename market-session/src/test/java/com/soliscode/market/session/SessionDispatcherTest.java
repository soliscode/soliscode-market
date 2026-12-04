/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Transport;

import static org.assertj.core.api.Assertions.assertThat;

/// SessionDispatcher: instrument-to-shard routing, CancelAll broadcast, queue-full back-pressure.
@Tag("unit")
class SessionDispatcherTest {

    private FakeTransport shard0;
    private FakeTransport shard1;
    private SessionDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        shard0 = new FakeTransport();
        shard1 = new FakeTransport();
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[]{shard0, shard1};
        // instrumentId 1 -> shard 0, instrumentId 2 -> shard 1
        int[] map = new int[]{0, 0, 1};
        dispatcher = new SessionDispatcher(shards, map);
    }

    private MatchingCommand command(final int commandType, final int instrumentId) {
        return new StubMatchingCommand(commandType, instrumentId, 0, 0);
    }

    @Test
    @DisplayName("should route to correct shard when instrument mapped to shard 0")
    void shouldRouteToCorrectShardWhenInstrumentMappedToShard0() {
        dispatcher.dispatch(command(CommandType.NEW_ORDER.wireValue(), 1));
        assertThat(shard0.sent).hasSize(1);
        assertThat(shard1.sent).isEmpty();
    }

    @Test
    @DisplayName("should route to different shard when instrument on shard 1")
    void shouldRouteToDifferentShardWhenInstrumentOnShard1() {
        dispatcher.dispatch(command(CommandType.NEW_ORDER.wireValue(), 2));
        assertThat(shard0.sent).isEmpty();
        assertThat(shard1.sent).hasSize(1);
    }

    @Test
    @DisplayName("should broadcast cancel all to all shards")
    void shouldBroadcastCancelAllToAllShards() {
        dispatcher.dispatch(command(CommandType.CANCEL_ALL.wireValue(), 0));
        assertThat(shard0.sent).hasSize(1);
        assertThat(shard1.sent).hasSize(1);
    }

    @Test
    @DisplayName("should broadcast kill switch session to all shards")
    void shouldBroadcastKillSwitchSessionToAllShards() {
        dispatcher.dispatch(command(CommandType.KILL_SWITCH_SESSION.wireValue(), 0));
        assertThat(shard0.sent).hasSize(1);
        assertThat(shard1.sent).hasSize(1);
    }

    @Test
    @DisplayName("should broadcast kill switch firm to all shards")
    void shouldBroadcastKillSwitchFirmToAllShards() {
        dispatcher.dispatch(command(CommandType.KILL_SWITCH_FIRM.wireValue(), 0));
        assertThat(shard0.sent).hasSize(1);
        assertThat(shard1.sent).hasSize(1);
    }

    @Test
    @DisplayName("should broadcast kill switch account to all shards")
    void shouldBroadcastKillSwitchAccountToAllShards() {
        dispatcher.dispatch(command(CommandType.KILL_SWITCH_ACCOUNT.wireValue(), 0));
        assertThat(shard0.sent).hasSize(1);
        assertThat(shard1.sent).hasSize(1);
    }

    @Test
    @DisplayName("should reject order when inbound queue full")
    void shouldRejectOrderWhenInboundQueueFull() {
        shard0.shouldReturnFull = true;
        boolean result = dispatcher.dispatch(command(CommandType.NEW_ORDER.wireValue(), 1));
        assertThat(result).isFalse();
    }

    @Test
    @DisplayName("should return true when command sent successfully")
    void shouldReturnTrueWhenCommandSentSuccessfully() {
        boolean result = dispatcher.dispatch(command(CommandType.NEW_ORDER.wireValue(), 1));
        assertThat(result).isTrue();
    }

    @Test
    @DisplayName("T-0520: a command with its block, and a suspended order's block, go to the instrument's shard")
    void aBlockGoesToItsInstrumentsShard() {
        NewOrderBlocksTest.BlockTransport first = new NewOrderBlocksTest.BlockTransport();
        NewOrderBlocksTest.BlockTransport second = new NewOrderBlocksTest.BlockTransport();
        @SuppressWarnings("unchecked")
        SessionDispatcher blocks = new SessionDispatcher(new Transport[] {first, second}, new int[] {0, 0, 1});
        ClientBlock block = new ClientBlock();
        assertThat(block.encode(ClientBlock.TYPE_ORDER, new OrderContext(5L, "C", 2, 1, 0, 2, 0, 1L, 1L, 0L, 0L, 1, 1,
                0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), null, null, null)).isTrue();

        assertThat(blocks.dispatch(command(CommandType.NEW_ORDER.wireValue(), 2), block)).isTrue();
        assertThat(blocks.dispatchSuspended(1, block)).isTrue();
        assertThat(blocks.dispatchSuspended(99, block)).as("an instrument off the map is on shard 0").isTrue();

        assertThat(second.sent).hasSize(1);
        assertThat(first.sent).isEmpty();
        assertThat(first.suspended).hasSize(2);
        assertThat(second.suspended).isEmpty();
    }

    @Test
    @DisplayName("T-0520: a transport that keeps no block sends the command, and takes no suspended order's entry")
    void aTransportWithoutALogEntryDropsTheBlock() {
        ClientBlock block = new ClientBlock();
        assertThat(dispatcher.dispatch(command(CommandType.NEW_ORDER.wireValue(), 2), block)).isTrue();
        assertThat(shard1.sent).as("the command, as before T-0520").hasSize(1);
        assertThat(dispatcher.dispatchSuspended(2, block)).as("nothing to send: the order is the session's").isTrue();
        assertThat(shard1.sent).hasSize(1);
        shard1.setShouldReturnFull(true);
        assertThat(dispatcher.dispatch(command(CommandType.NEW_ORDER.wireValue(), 2), block)).isFalse();
    }

    @Test
    @DisplayName("T-0543: one transport that serves every slot, as a matching cluster's, gets a session entry once")
    void aSessionEntryGoesOnceToATransportThatServesEverySlot() {
        NewOrderBlocksTest.BlockTransport cluster = new NewOrderBlocksTest.BlockTransport();
        @SuppressWarnings("unchecked")
        SessionDispatcher sessions = new SessionDispatcher(new Transport[] {cluster, cluster, cluster},
                new int[] {0, 1, 2});

        assertThat(sessions.dispatchSession(true, 7, "TRADER1", 1L)).isTrue();
        assertThat(sessions.dispatchSession(false, 7, "TRADER1", 0L)).isTrue();

        assertThat(cluster.sessions).containsExactly(
                new NewOrderBlocksTest.SessionEntry(true, 7, "TRADER1", 1L),
                new NewOrderBlocksTest.SessionEntry(false, 7, "TRADER1", 0L));
    }

    @Test
    @DisplayName("T-0543: transports that differ get a session entry once each, also one that serves two slots")
    void aSessionEntryGoesOnceToEachDistinctTransport() {
        NewOrderBlocksTest.BlockTransport first = new NewOrderBlocksTest.BlockTransport();
        NewOrderBlocksTest.BlockTransport second = new NewOrderBlocksTest.BlockTransport();
        @SuppressWarnings("unchecked")
        SessionDispatcher sessions = new SessionDispatcher(new Transport[] {first, second, first},
                new int[] {0, 1, 2});

        assertThat(sessions.dispatchSession(true, 9, "TRADER2", 4L)).isTrue();

        NewOrderBlocksTest.SessionEntry logon = new NewOrderBlocksTest.SessionEntry(true, 9, "TRADER2", 4L);
        assertThat(first.sessions).containsExactly(logon);
        assertThat(second.sessions).containsExactly(logon);
    }

    @Test
    @DisplayName("T-0543: a session entry that one transport refuses answers false, and the others still get it")
    void aSessionEntryThatATransportRefusesAnswersFalse() {
        NewOrderBlocksTest.BlockTransport refusing = new NewOrderBlocksTest.BlockTransport();
        NewOrderBlocksTest.BlockTransport taking = new NewOrderBlocksTest.BlockTransport();
        refusing.closed = true;
        @SuppressWarnings("unchecked")
        SessionDispatcher sessions = new SessionDispatcher(new Transport[] {refusing, taking}, new int[] {0, 1});

        assertThat(sessions.dispatchSession(true, 9, "TRADER2", 4L)).isFalse();

        assertThat(refusing.sessions).isEmpty();
        assertThat(taking.sessions).hasSize(1);
    }

    @Test
    @DisplayName("T-0543: a transport that keeps no log takes a session entry and a suspended order's end")
    void aTransportWithoutALogTakesTheNewEntriesAndSendsNothing() {
        assertThat(dispatcher.dispatchSession(true, 7, "TRADER1", 1L)).isTrue();
        assertThat(dispatcher.dispatchSuspendedEnd(2, 5L, Transport.END_CANCELLED, "CXL-5", 3L)).isTrue();
        assertThat(shard0.sent).isEmpty();
        assertThat(shard1.sent).isEmpty();
    }

    @Test
    @DisplayName("T-0543: a suspended order's end goes to its instrument's shard, as it was given")
    void aSuspendedOrdersEndGoesToItsInstrumentsShard() {
        NewOrderBlocksTest.BlockTransport first = new NewOrderBlocksTest.BlockTransport();
        NewOrderBlocksTest.BlockTransport second = new NewOrderBlocksTest.BlockTransport();
        @SuppressWarnings("unchecked")
        SessionDispatcher ends = new SessionDispatcher(new Transport[] {first, second}, new int[] {0, 0, 1});

        assertThat(ends.dispatchSuspendedEnd(2, 5L, Transport.END_CANCELLED, "CXL-5", 12L)).isTrue();
        assertThat(ends.dispatchSuspendedEnd(1, 6L, Transport.END_EXPIRED, "", 0L)).isTrue();
        assertThat(ends.dispatchSuspendedEnd(99, 7L, Transport.END_EXPIRED, "", 0L))
                .as("an instrument off the map is on shard 0").isTrue();
        second.closed = true;
        assertThat(ends.dispatchSuspendedEnd(2, 8L, Transport.END_EXPIRED, "", 0L)).isFalse();

        assertThat(second.ends)
                .containsExactly(new NewOrderBlocksTest.End(2, 5L, Transport.END_CANCELLED, "CXL-5", 12L));
        assertThat(first.ends).containsExactly(new NewOrderBlocksTest.End(1, 6L, Transport.END_EXPIRED, "", 0L),
                new NewOrderBlocksTest.End(99, 7L, Transport.END_EXPIRED, "", 0L));
        assertThat(Transport.END_EXPIRED).isNotEqualTo(Transport.END_CANCELLED);
    }

    @Test
    @DisplayName("T-0543: a broadcast command and a single-shard command carry the client's sequence number")
    void aBroadcastAndASingleShardCommandCarryTheClientSequence() {
        NewOrderBlocksTest.BlockTransport first = new NewOrderBlocksTest.BlockTransport();
        NewOrderBlocksTest.BlockTransport second = new NewOrderBlocksTest.BlockTransport();
        @SuppressWarnings("unchecked")
        SessionDispatcher sequenced = new SessionDispatcher(new Transport[] {first, second}, new int[] {0, 0, 1});

        assertThat(sequenced.dispatch(command(CommandType.CANCEL_ALL.wireValue(), 0), 31L)).isTrue();
        assertThat(sequenced.dispatch(command(CommandType.CANCEL.wireValue(), 2), 32L)).isTrue();
        assertThat(sequenced.dispatch(command(CommandType.CANCEL.wireValue(), 1))).isTrue();

        assertThat(first.plainSequences).as("the broadcast, then the command without a number: 0")
                .containsExactly(31L, 0L);
        assertThat(second.plainSequences).containsExactly(31L, 32L);
    }

    @Test
    @DisplayName("T-0543: a command with its block, and a suspended order's block, carry the client's sequence number")
    void aBlockCarriesTheClientSequence() {
        NewOrderBlocksTest.BlockTransport first = new NewOrderBlocksTest.BlockTransport();
        @SuppressWarnings("unchecked")
        SessionDispatcher sequenced = new SessionDispatcher(new Transport[] {first}, new int[] {0, 0});
        ClientBlock block = new ClientBlock();
        assertThat(block.encode(ClientBlock.TYPE_ORDER, new OrderContext(5L, "C", 1, 1, 0, 2, 0, 1L, 1L, 0L, 0L, 1, 1,
                0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), null, null, null)).isTrue();

        assertThat(sequenced.dispatch(command(CommandType.NEW_ORDER.wireValue(), 1), block, 33L)).isTrue();
        assertThat(sequenced.dispatch(command(CommandType.NEW_ORDER.wireValue(), 1), block)).isTrue();
        assertThat(sequenced.dispatchSuspended(1, block, 34L)).isTrue();
        assertThat(sequenced.dispatchSuspended(1, block)).isTrue();

        assertThat(first.sentSequences).containsExactly(33L, 0L);
        assertThat(first.suspendedSequences).containsExactly(34L, 0L);
    }

    // --- Stub implementations ---

    static class FakeTransport implements Transport<MatchingCommand, MatchingEvent> {
        private final List<MatchingCommand> sent = new ArrayList<>();
        private boolean shouldReturnFull = false;

        List<MatchingCommand> sent() { return sent; }
        void setShouldReturnFull(final boolean value) { this.shouldReturnFull = value; }

        @Override
        public boolean send(final MatchingCommand command) {
            if (shouldReturnFull) {
                return false;
            }
            sent.add(command);
            return true;
        }

        @Override public @Nullable MatchingEvent poll() { return null; }
        @Override public int drain(final Consumer<MatchingEvent> handler, final int limit) { return 0; }
        @Override public void close() { }
    }

    static class StubMatchingCommand implements MatchingCommand {
        private final int commandType;
        private final int instrumentId;
        private final int sessionId;
        private final long orderId;

        StubMatchingCommand(final int commandTypeArg, final int instrumentIdArg, final int sessionIdArg,
                            final long orderIdArg) {
            this.commandType = commandTypeArg;
            this.instrumentId = instrumentIdArg;
            this.sessionId = sessionIdArg;
            this.orderId = orderIdArg;
        }

        @Override public int commandType() { return commandType; }
        @Override public int sessionId() { return sessionId; }
        @Override public int instrumentId() { return instrumentId; }
        @Override public long orderId() { return orderId; }
        @Override public int side() { return 0; }
        @Override public int orderType() { return 0; }
        @Override public int accountId() { return 0; }
        @Override public int firmId() { return 0; }
        @Override public long price() { return 0; }
        @Override public long stopPrice() { return 0; }
        @Override public long quantity() { return 0; }
        @Override public long displayQuantity() { return 0; }
        @Override public long minQuantity() { return 0; }
        @Override public long receiptTimestampNs() { return 0; }
        @Override public String clOrdId() { return ""; }
    }

    /// T-0150 — broadcast partial failure: when one shard's queue is full,
    /// dispatch must return false so the caller can handle the failure
    /// (never a silent partial broadcast).
    @Test
    @DisplayName("should return false when broadcast partially fails")
    void shouldReturnFalseWhenBroadcastPartiallyFails() {
        FakeTransport healthyShard = new FakeTransport();
        FakeTransport fullShard = new FakeTransport();
        fullShard.setShouldReturnFull(true);
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] twoShards =
                new Transport[]{healthyShard, fullShard};
        SessionDispatcher partialDispatcher = new SessionDispatcher(twoShards, new int[]{0, 1});

        boolean ok = partialDispatcher.dispatch(new StubMatchingCommand(
                CommandType.CANCEL_ALL.wireValue(), 0, 7, 0));

        assertThat(ok).as("partial broadcast failure surfaces as false").isFalse();
        assertThat(healthyShard.sent()).as("healthy shard still received the broadcast").hasSize(1);
        assertThat(fullShard.sent()).isEmpty();
    }
}
