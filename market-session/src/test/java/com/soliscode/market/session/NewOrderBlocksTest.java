/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.ExecInstFlags;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0520 — the client block of a new order on its way to the matching shard: a new order's command
/// goes with it, a suspended order's entry is the block alone, and a block is never cut.
@Tag("unit")
class NewOrderBlocksTest {

    private final BlockTransport shard0 = new BlockTransport();
    private final BlockTransport shard1 = new BlockTransport();
    @SuppressWarnings("unchecked")
    private final SessionDispatcher dispatcher = new SessionDispatcher(new Transport[] {shard0, shard1},
            new int[] {0, 0, 1});
    private final OrderContextStore store = new OrderContextStore();
    private final List<String> rejects = new ArrayList<>();
    private final ArtioFixTranslator.RejectionCallback sink = new ArtioFixTranslator.RejectionCallback() {
        @Override
        public void rejectOrder(final long orderId, final String reason) {
            rejects.add(orderId + ":" + reason);
        }

        @Override
        public void rejectCancel(final String reason) {
            rejects.add("CANCEL:" + reason);
        }
    };

    @Test
    @DisplayName("a new order's command is dispatched with its block, to its instrument's shard")
    void aNewOrdersCommandGoesWithItsBlock() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        OrderContext order = order(11L, "CL-11", 2, ExecInstFlags.PDI);
        assertThat(blocks.make(order, "ACC-1", "SENDER", "6")).isTrue();
        blocks.accepted(11L);

        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 2, 11L))).isTrue();

        assertThat(shard0.sent).isEmpty();
        assertThat(shard1.plain).isEmpty();
        assertThat(shard1.sent).hasSize(1);
        ClientBlock.Order read = ClientBlock.decode(shard1.sent.get(0), 0, shard1.sent.get(0).length);
        assertThat(read.type()).isEqualTo(ClientBlock.TYPE_ORDER);
        assertThat(read.order()).isEqualTo(order);
        assertThat(read.account()).isEqualTo("ACC-1");
        assertThat(read.senderCompId()).isEqualTo("SENDER");
        assertThat(read.execInstText()).isEqualTo("6");
    }

    @Test
    @DisplayName("any other command goes alone: a cancel, another order's command, an order not accepted")
    void anyOtherCommandGoesAlone() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        assertThat(blocks.make(order(11L, "CL-11", 1, 0), null, "SENDER", null)).isTrue();

        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 1, 11L)))
                .as("made, and not accepted: a check refused it after").isTrue();
        blocks.accepted(11L);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL, 1, 11L))).isTrue();
        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 1, 12L))).isTrue();
        assertThat(shard0.plain).hasSize(3);
        assertThat(shard0.sent).isEmpty();

        assertThat(blocks.make(order(13L, "CL-13", 1, 0), null, "SENDER", null)).isTrue();
        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 1, 11L)))
                .as("a new block is of no order until that order is accepted").isTrue();
        assertThat(shard0.plain).hasSize(4);
    }

    @Test
    @DisplayName("an order whose block would be longer than an entry holds is not made, and never cut")
    void aBlockThatDoesNotFitIsNotMade() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        assertThat(blocks.make(order(1L, "C".repeat(ClientBlock.MAX_LENGTH), 1, 0), null, "SENDER", null)).isFalse();
        assertThat(blocks.make(order(1L, "C".repeat(600), 1, 0), "A".repeat(600), "S".repeat(600), null))
                .as("texts that fit one by one, and not together").isFalse();
        assertThat(blocks.make(order(1L, "C".repeat(300), 1, 0), "A".repeat(300), "SENDER", null))
                .as("texts longer than 255 bytes are kept whole").isTrue();
        assertThat(NewOrderBlocks.TOO_LONG_TEXT).contains(String.valueOf(ClientBlock.MAX_LENGTH));
    }

    @Test
    @DisplayName("a suspended order's entry is its block alone, sent to its instrument's shard")
    void aSuspendedOrdersEntryIsItsBlockAlone() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        OrderContext order = order(21L, "CL-21", 2, ExecInstFlags.SUSPEND);
        assertThat(blocks.make(order, null, "SENDER", "S")).isTrue();
        assertThat(blocks.sendSuspended(order, sink)).as("no dispatcher yet: as before T-0520").isTrue();
        assertThat(shard1.suspended).isEmpty();

        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        assertThat(blocks.sendSuspended(order, sink)).isTrue();

        assertThat(shard1.suspended).hasSize(1);
        assertThat(shard0.suspended).isEmpty();
        ClientBlock.Order read = ClientBlock.decode(shard1.suspended.get(0), 0, shard1.suspended.get(0).length);
        assertThat(read.type()).as("the block says that the order is suspended").isEqualTo(ClientBlock.TYPE_SUSPENDED);
        assertThat(read.order().clOrdId()).isEqualTo("CL-21");
        assertThat(read.execInstText()).isEqualTo("S");
        assertThat(rejects).isEmpty();
    }

    @Test
    @DisplayName("a suspended order whose entry cannot be sent is dropped and refused")
    void aSuspendedOrderThatCannotBeSentIsDroppedAndRefused() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        OrderContext order = order(31L, "CL-31", 1, ExecInstFlags.SUSPEND);
        store.put(new MutableOrderContext(order, "AAPL", null, "SENDER"));
        assertThat(blocks.make(order, null, "SENDER", "S")).isTrue();
        shard0.closed = true;

        assertThat(blocks.sendSuspended(order, sink)).isFalse();

        assertThat(store.get(31L)).as("its context is gone").isNull();
        assertThat(store.lookupByClOrdId("CL-31")).isNull();
        assertThat(rejects).hasSize(1).first().asString().startsWith("31:").contains("Venue busy");
    }

    private static OrderContext order(final long orderId, final String clOrdId, final int instrumentId,
            final int execInst) {
        return new OrderContext(orderId, clOrdId, instrumentId, 7, 1, 2, 1, 100_0000L, 100L, 0L, 0L, 1, 1, 0L, 5L,
                null, 0L, (byte) 0, 0, 0L, execInst);
    }

    private static MatchingCommand command(final CommandType type, final int instrumentId, final long orderId) {
        return new SessionDispatcherTest.StubMatchingCommand(type.wireValue(), instrumentId, 7, orderId);
    }

    /// A shard's transport that keeps the blocks it is given, as a matching cluster's does.
    static final class BlockTransport implements Transport<MatchingCommand, MatchingEvent> {
        final List<MatchingCommand> plain = new ArrayList<>();
        final List<byte[]> sent = new ArrayList<>();
        final List<byte[]> suspended = new ArrayList<>();
        boolean closed;

        @Override
        public boolean send(final MatchingCommand command) {
            plain.add(command);
            return !closed;
        }

        @Override
        public boolean send(final MatchingCommand command, final ClientBlock block) {
            sent.add(Arrays.copyOf(block.bytes(), block.length()));
            return !closed;
        }

        @Override
        public boolean sendSuspended(final int instrumentId, final ClientBlock block) {
            if (closed) {
                return false;
            }
            suspended.add(Arrays.copyOf(block.bytes(), block.length()));
            return true;
        }

        @Override
        public @Nullable MatchingEvent poll() {
            return null;
        }

        @Override
        public int drain(final Consumer<MatchingEvent> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
        }
    }
}
