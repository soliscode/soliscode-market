/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClOrdIdWriter;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0520 — the client block of a new order on its way to the matching shard: a new order's command
/// goes with it, a suspended order's entry is the block alone, and a block is never cut. T-0543 — a
/// replace's command has a block too, every entry carries the number of the client's message, a
/// block the counted exposure value, and a suspended order's cancel is an end entry.
@Tag("unit")
class NewOrderBlocksTest {

    private final BlockTransport shard0 = new BlockTransport();
    private final BlockTransport shard1 = new BlockTransport();
    @SuppressWarnings("unchecked")
    private final SessionDispatcher dispatcher = new SessionDispatcher(new Transport[] {shard0, shard1},
            new int[] {0, 0, 1});
    private final OrderContextStore store = new OrderContextStore();
    private final List<String> rejects = new ArrayList<>();
    /// The orders whose suspended cancel the sink was told of, in order.
    private final List<Long> toldCancelled = new ArrayList<>();
    private final ArtioFixTranslator.RejectionCallback sink = new ArtioFixTranslator.RejectionCallback() {
        @Override
        public void onSuspendedCancel(final MutableOrderContext ctx) {
            toldCancelled.add(ctx.orderId());
        }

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
        blocks.accepted(11L, 0L);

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
        blocks.accepted(11L, 0L);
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
        assertThat(blocks.sendSuspended(context(order), 0L, sink)).as("no dispatcher yet: as before T-0520").isTrue();
        assertThat(shard1.suspended).isEmpty();

        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        assertThat(blocks.sendSuspended(context(order), 0L, sink)).isTrue();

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
        MutableOrderContext ctx = context(order);
        store.put(ctx);
        assertThat(blocks.make(order, null, "SENDER", "S")).isTrue();
        shard0.closed = true;

        assertThat(blocks.sendSuspended(ctx, 0L, sink)).isFalse();

        assertThat(store.get(31L)).as("its context is gone").isNull();
        assertThat(store.lookupByClOrdId("CL-31")).isNull();
        assertThat(rejects).hasSize(1).first().asString().startsWith("31:").contains("Venue busy");
    }

    @Test
    @DisplayName("T-0543: the client's sequence number goes with a new order's command and its block")
    void theClientSequenceGoesWithANewOrdersCommandAndBlock() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.clientSequence(41L);
        assertThat(blocks.make(order(11L, "CL-11", 2, 0), null, "SENDER", null)).isTrue();
        blocks.accepted(11L, 0L);

        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 2, 11L))).isTrue();

        assertThat(shard1.sent).hasSize(1);
        assertThat(shard1.sentSequences).containsExactly(41L);
        assertThat(shard1.plain).isEmpty();
    }

    @Test
    @DisplayName("T-0543: the client's sequence number goes with a command that has no block, and follows the message")
    void theClientSequenceGoesWithACommandThatHasNoBlock() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL, 1, 11L)))
                .as("no number set yet: a command that the gateway made").isTrue();
        blocks.clientSequence(42L);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL, 1, 11L))).isTrue();
        blocks.clientSequence(43L);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL_ALL, 0, 0L))).isTrue();

        assertThat(shard0.plain).hasSize(3);
        assertThat(shard0.plainSequences).containsExactly(0L, 42L, 43L);
        assertThat(shard1.plainSequences).as("the broadcast, on the other shard").containsExactly(43L);
        assertThat(shard0.sent).isEmpty();
    }

    @Test
    @DisplayName("T-0543: the client's sequence number goes with a suspended order's entry and with its end")
    void theClientSequenceGoesWithASuspendedOrdersEntryAndItsEnd() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        OrderContext order = order(21L, "CL-21", 2, ExecInstFlags.SUSPEND);
        MutableOrderContext ctx = context(order);
        blocks.clientSequence(44L);
        assertThat(blocks.make(order, null, "SENDER", "S")).isTrue();
        assertThat(blocks.sendSuspended(ctx, 0L, sink)).isTrue();
        blocks.clientSequence(45L);
        assertThat(blocks.endCancelled(ctx, "CXL-21", store, sink)).isTrue();

        assertThat(shard1.suspendedSequences).containsExactly(44L);
        assertThat(shard1.ends).containsExactly(new End(2, 21L, Transport.END_CANCELLED, "CXL-21", 45L));
        assertThat(shard0.ends).isEmpty();
        assertThat(shard1.plain).as("no command: the engine never had the order").isEmpty();
    }

    @Test
    @DisplayName("T-0543: the counted value of a new order, a replace and a suspended order is in the block sent")
    void theCountedValueIsInTheBlockThatTheTransportReceives() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));

        assertThat(blocks.make(order(11L, "CL-11", 1, 0), null, "SENDER", null)).isTrue();
        blocks.accepted(11L, 1_000_000L);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 1, 11L))).isTrue();
        assertThat(decode(shard0.sent.get(0)).counted()).isEqualTo(1_000_000L);

        assertThat(replace(blocks, order(11L, "CL-12", 1, 0), null, null)).isTrue();
        blocks.acceptedReplace(11L, 2_500_000L);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL_REPLACE, 1, 11L))).isTrue();
        assertThat(decode(shard0.sent.get(1)).counted()).isEqualTo(2_500_000L);

        OrderContext suspended = order(13L, "CL-13", 1, ExecInstFlags.SUSPEND);
        assertThat(blocks.make(suspended, null, "SENDER", "S")).isTrue();
        assertThat(blocks.sendSuspended(context(suspended), 3_750_000L, sink)).isTrue();
        assertThat(decode(shard0.suspended.get(0)).counted()).isEqualTo(3_750_000L);

        assertThat(blocks.make(order(14L, "CL-14", 1, 0), null, "SENDER", null)).isTrue();
        blocks.accepted(14L, 0L);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 1, 14L))).isTrue();
        assertThat(decode(shard0.sent.get(2)).counted()).as("a new block does not keep the last one's value")
                .isZero();
    }

    @Test
    @DisplayName("T-0584: the counts that the checks hold for a new order, a replace and a suspended order are in the "
            + "block sent: the session's and the firm's values, the resting count and the notional basis")
    void theFirmCountsAreInTheBlockThatTheTransportReceives() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        NotionalBasis par = new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 100L);
        PreTradeValidator checks = mock(PreTradeValidator.class);
        when(checks.notionalBasis(1)).thenReturn(par);
        when(checks.notionalBasis(2)).thenReturn(NotionalBasis.DEFAULT);

        when(checks.lastSessionCounted()).thenReturn(1_000L);
        when(checks.firmCountedOf(11L)).thenReturn(2_000L);
        when(checks.restingCountedOf(11L, false)).thenReturn(true);
        assertThat(blocks.make(order(11L, "CL-11", 1, 0), null, "SENDER", null)).isTrue();
        blocks.accepted(11L, 1, checks);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 1, 11L))).isTrue();
        ClientBlock.Order sent = decode(shard0.sent.get(0));
        assertThat(sent.counted()).isEqualTo(1_000L);
        assertThat(sent.firmCounted()).isEqualTo(2_000L);
        assertThat(sent.restingCounted()).isTrue();
        assertThat(sent.basis()).isEqualTo(par);

        when(checks.lastSessionCounted()).thenReturn(0L);
        when(checks.firmCountedOf(11L)).thenReturn(3_500L);
        when(checks.restingCountedOf(11L, true)).thenReturn(false);
        assertThat(replace(blocks, order(11L, "CL-12", 2, 0), null, null)).isTrue();
        blocks.acceptedReplace(11L, 2, checks);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL_REPLACE, 2, 11L))).isTrue();
        ClientBlock.Order replaced = decode(shard1.sent.get(0));
        assertThat(replaced.type()).isEqualTo(ClientBlock.TYPE_REPLACE);
        assertThat(replaced.counted()).isZero();
        assertThat(replaced.firmCounted()).as("as the firm's tracker holds it after the replace").isEqualTo(3_500L);
        assertThat(replaced.restingCounted()).as("a replace asks the counts").isFalse();
        assertThat(replaced.basis()).as("the replace's instrument's").isEqualTo(NotionalBasis.DEFAULT);

        OrderContext suspended = order(13L, "CL-13", 1, ExecInstFlags.SUSPEND);
        when(checks.lastSessionCounted()).thenReturn(4_000L);
        when(checks.firmCountedOf(13L)).thenReturn(5_000L);
        when(checks.restingCountedOf(13L, false)).thenReturn(true);
        assertThat(blocks.make(suspended, null, "SENDER", "S")).isTrue();
        assertThat(blocks.sendSuspended(context(suspended), checks, sink)).isTrue();
        ClientBlock.Order entry = decode(shard0.suspended.get(0));
        assertThat(entry.type()).isEqualTo(ClientBlock.TYPE_SUSPENDED);
        assertThat(entry.counted()).isEqualTo(4_000L);
        assertThat(entry.firmCounted()).isEqualTo(5_000L);
        assertThat(entry.restingCounted()).isTrue();
        assertThat(entry.basis()).isEqualTo(par);
        assertThat(rejects).isEmpty();
    }

    @Test
    @DisplayName("T-0587 review: the checks are told when the command or suspended entry they accepted cannot be "
            + "dispatched, and only then")
    void theChecksAreToldOfACommandThatCannotBeDispatched() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        PreTradeValidator checks = mock(PreTradeValidator.class);
        when(checks.notionalBasis(1)).thenReturn(NotionalBasis.DEFAULT);

        assertThat(blocks.make(order(11L, "CL-11", 1, 0), null, "SENDER", null)).isTrue();
        blocks.accepted(11L, 1, checks);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 1, 11L))).isTrue();
        verify(checks, never()).notDispatched();

        shard0.closed = true;
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL, 1, 11L)))
                .as("a command the checks did not accept").isFalse();
        verify(checks, never()).notDispatched();

        assertThat(blocks.make(order(12L, "CL-12", 1, 0), null, "SENDER", null)).isTrue();
        blocks.accepted(12L, 1, checks);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 1, 12L))).isFalse();
        verify(checks, times(1)).notDispatched();

        assertThat(replace(blocks, order(11L, "CL-13", 1, 0), null, null)).isTrue();
        blocks.acceptedReplace(11L, 1, checks);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL_REPLACE, 1, 11L))).isFalse();
        verify(checks, times(2)).notDispatched();

        OrderContext suspended = order(14L, "CL-14", 1, ExecInstFlags.SUSPEND);
        MutableOrderContext ctx = context(suspended);
        store.put(ctx);
        assertThat(blocks.make(suspended, null, "SENDER", "S")).isTrue();
        assertThat(blocks.sendSuspended(ctx, checks, sink)).isFalse();
        verify(checks, times(3)).notDispatched();
    }

    @Test
    @DisplayName("T-0584: a block made after one with firm counts does not keep them")
    void aNewBlockDoesNotKeepTheLastOnesFirmCounts() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        PreTradeValidator checks = mock(PreTradeValidator.class);
        when(checks.notionalBasis(1)).thenReturn(new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 9L));
        when(checks.firmCountedOf(11L)).thenReturn(2_000L);
        when(checks.restingCountedOf(11L, false)).thenReturn(true);
        assertThat(blocks.make(order(11L, "CL-11", 1, 0), null, "SENDER", null)).isTrue();
        blocks.accepted(11L, 1, checks);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 1, 11L))).isTrue();

        assertThat(blocks.make(order(14L, "CL-14", 1, 0), null, "SENDER", null)).isTrue();
        blocks.accepted(14L, 0L);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 1, 14L))).isTrue();

        ClientBlock.Order next = decode(shard0.sent.get(1));
        assertThat(next.firmCounted()).isZero();
        assertThat(next.restingCounted()).isFalse();
        assertThat(next.basis()).isEqualTo(NotionalBasis.DEFAULT);
    }

    @Test
    @DisplayName("T-0543: a replace's command goes with a replace block: the replacement, under the replace's ClOrdID")
    void aReplacesCommandGoesWithAReplaceBlock() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.clientSequence(46L);
        OrderContext replacement = new OrderContext(11L, "CL-REPLACE", 2, 7, 1, 2, 6, 101_0000L, 250L, 50L, 10L, 1, 1,
                1_700_000_000_000L, 5L, "20261231", 0L, (byte) 0, 0, 0L, ExecInstFlags.PDI);
        assertThat(replace(blocks, replacement, "ACC-2", "6")).isTrue();
        blocks.acceptedReplace(11L, 0L);

        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL_REPLACE, 2, 11L))).isTrue();

        assertThat(shard1.plain).isEmpty();
        assertThat(shard1.sentCommands).hasSize(1);
        assertThat(shard1.sentCommands.get(0).commandType()).isEqualTo(CommandType.CANCEL_REPLACE.wireValue());
        assertThat(shard1.sentSequences).containsExactly(46L);
        ClientBlock.Order read = decode(shard1.sent.get(0));
        assertThat(read.type()).isEqualTo(ClientBlock.TYPE_REPLACE);
        assertThat(read.order()).as("the order as it is after the replace").isEqualTo(replacement);
        assertThat(read.order().clOrdId()).as("the replace's own ClOrdID").isEqualTo("CL-REPLACE");
        assertThat(read.account()).isEqualTo("ACC-2");
        assertThat(read.senderCompId()).isEqualTo("SENDER");
        assertThat(read.execInstText()).isEqualTo("6");
    }

    @Test
    @DisplayName("T-0543: a block goes with one command only: the same command sent again goes alone")
    void aBlockGoesWithOneCommandOnly() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        assertThat(blocks.make(order(11L, "CL-11", 1, 0), null, "SENDER", null)).isTrue();
        blocks.accepted(11L, 0L);
        MatchingCommand newOrder = command(CommandType.NEW_ORDER, 1, 11L);
        assertThat(blocks.dispatch(dispatcher, newOrder)).isTrue();
        assertThat(blocks.dispatch(dispatcher, newOrder)).isTrue();
        assertThat(shard0.sent).hasSize(1);
        assertThat(shard0.plain).containsExactly(newOrder);

        assertThat(replace(blocks, order(11L, "CL-12", 1, 0), null, null)).isTrue();
        blocks.acceptedReplace(11L, 0L);
        MatchingCommand replace = command(CommandType.CANCEL_REPLACE, 1, 11L);
        assertThat(blocks.dispatch(dispatcher, replace)).isTrue();
        assertThat(blocks.dispatch(dispatcher, replace)).isTrue();
        assertThat(shard0.sent).hasSize(2);
        assertThat(shard0.plain).containsExactly(newOrder, replace);
    }

    @Test
    @DisplayName("T-0543: a block goes only with the command of its own kind: a replace block with no new order")
    void aBlockGoesOnlyWithTheCommandOfItsOwnKind() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        assertThat(replace(blocks, order(11L, "CL-12", 1, 0), null, null)).isTrue();
        blocks.acceptedReplace(11L, 0L);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 1, 11L))).isTrue();
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL, 1, 11L))).isTrue();
        assertThat(shard0.sent).as("neither is the replace").isEmpty();
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL_REPLACE, 1, 11L))).isTrue();
        assertThat(shard0.sent).hasSize(1);

        assertThat(blocks.make(order(12L, "CL-13", 1, 0), null, "SENDER", null)).isTrue();
        blocks.accepted(12L, 0L);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL_REPLACE, 1, 12L))).isTrue();
        assertThat(shard0.sent).as("a new order's block does not go with a replace of that order").hasSize(1);
        assertThat(shard0.plain).hasSize(3);
    }

    @Test
    @DisplayName("T-0543: a replace block made and not accepted goes with no command")
    void aReplaceBlockMadeAndNotAcceptedGoesWithNoCommand() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        assertThat(blocks.make(order(11L, "CL-11", 1, 0), null, "SENDER", null)).isTrue();
        blocks.accepted(11L, 0L);
        assertThat(replace(blocks, order(11L, "CL-12", 1, 0), null, null))
                .as("made over an accepted new order's block that was never dispatched").isTrue();

        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL_REPLACE, 1, 11L)))
                .as("a check refused the replace after its block was made").isTrue();
        assertThat(blocks.dispatch(dispatcher, command(CommandType.NEW_ORDER, 1, 11L)))
                .as("the replace's block is not the new order's").isTrue();

        assertThat(shard0.sent).isEmpty();
        assertThat(shard0.plain).hasSize(2);
    }

    @Test
    @DisplayName("T-0543: a replace whose block would be longer than an entry holds is not made")
    void aReplaceBlockThatDoesNotFitIsNotMade() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        assertThat(replace(blocks, order(1L, "C".repeat(ClientBlock.MAX_LENGTH), 1, 0), null, null))
                .isFalse();
        OrderContext long600 = order(1L, "C".repeat(600), 1, 0);
        assertThat(blocks.makeReplace(long600, context(long600), request("A".repeat(600), null, false),
                "S".repeat(600), true))
                .as("texts that fit one by one, and not together").isFalse();
        blocks.acceptedReplace(1L, 0L);
        assertThat(replace(blocks, order(1L, "C".repeat(300), 1, 0), "A".repeat(300), null)).isTrue();
        assertThat(ClientBlock.MAX_LENGTH).as("T-0543: the entry's header grew by the client sequence").isEqualTo(1856);
    }

    /// A suspended order in the store, under its own `ClOrdID`.
    private MutableOrderContext suspendedInStore(final long orderId, final String clOrdId) {
        MutableOrderContext ctx = context(order(orderId, clOrdId, 2, ExecInstFlags.SUSPEND));
        ctx.markSuspended();
        store.put(ctx);
        return ctx;
    }

    @Test
    @DisplayName("T-0543: an end that is taken marks the order, tells the tracker and the sink once, and renames it")
    void anEndThatIsTakenMarksRenamesAndTellsOnce() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        List<Long> ended = new ArrayList<>();
        blocks.suspendedExpiry(ctx -> { }, ended::add);
        MutableOrderContext ctx = suspendedInStore(21L, "CL-21");
        blocks.clientSequence(50L);

        assertThat(blocks.endCancelled(ctx, "CXL-A", store, sink)).isTrue();

        assertThat(shard1.ends).containsExactly(new End(2, 21L, Transport.END_CANCELLED, "CXL-A", 50L));
        assertThat(ctx.isCancelRequested()).isTrue();
        assertThat(ended).containsExactly(21L);
        assertThat(toldCancelled).containsExactly(21L);
        assertThat(ctx.clOrdId()).isEqualTo("CXL-A");
        assertThat(store.lookupByClOrdId("CXL-A")).isEqualTo(21L);
        assertThat(shard1.plain).isEmpty();
        assertThat(shard0.plain).isEmpty();
    }

    @Test
    @DisplayName("T-0543: a second cancel after a taken end sends no entry, and renames and tells the sink again")
    void aSecondCancelAfterATakenEndSendsNoEntryAndRenamesAgain() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        List<Long> ended = new ArrayList<>();
        blocks.suspendedExpiry(ctx -> { }, ended::add);
        MutableOrderContext ctx = suspendedInStore(21L, "CL-21");
        blocks.clientSequence(50L);
        assertThat(blocks.endCancelled(ctx, "CXL-A", store, sink)).isTrue();

        blocks.clientSequence(51L);
        shard1.closed = true;
        assertThat(blocks.endCancelled(ctx, "CXL-B", store, sink)).as("none is due: the shard is not asked").isTrue();

        assertThat(shard1.ends).containsExactly(new End(2, 21L, Transport.END_CANCELLED, "CXL-A", 50L));
        assertThat(ended).as("the tracker was told once").containsExactly(21L);
        assertThat(toldCancelled).as("the sink is told of each cancel, as before T-0543").containsExactly(21L, 21L);
        assertThat(ctx.clOrdId()).isEqualTo("CXL-B");
        assertThat(store.lookupByClOrdId("CXL-B")).isEqualTo(21L);
    }

    @Test
    @DisplayName("T-0543: an end that the shard does not take changes nothing, and the next cancel sends it")
    void anEndNotTakenChangesNothingAndTheNextCancelSendsIt() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        List<Long> ended = new ArrayList<>();
        blocks.suspendedExpiry(ctx -> { }, ended::add);
        MutableOrderContext ctx = suspendedInStore(22L, "CL-22");
        shard1.closed = true;
        blocks.clientSequence(60L);

        assertThat(blocks.endCancelled(ctx, "CXL-A", store, sink)).isFalse();

        assertThat(shard1.ends).isEmpty();
        assertThat(ctx.isCancelRequested()).as("not marked: the end is still due").isFalse();
        assertThat(ended).as("its expiry is still followed").isEmpty();
        assertThat(toldCancelled).as("the sink is not told").isEmpty();
        assertThat(ctx.clOrdId()).as("it keeps its ClOrdID").isEqualTo("CL-22");
        assertThat(store.lookupByClOrdId("CL-22")).isEqualTo(22L);
        assertThat(store.lookupByClOrdId("CXL-A")).as("the cancel's ClOrdID names nothing").isNull();
        assertThat(ctx.suspendedEndClaim()).as("T-0587 review: the claim is given back")
                .isEqualTo(MutableOrderContext.END_UNCLAIMED);

        shard1.closed = false;
        blocks.clientSequence(61L);
        assertThat(blocks.endCancelled(ctx, "CXL-B", store, sink)).isTrue();

        assertThat(shard1.ends).containsExactly(new End(2, 22L, Transport.END_CANCELLED, "CXL-B", 61L));
        assertThat(ctx.isCancelRequested()).isTrue();
        assertThat(ended).as("told once").containsExactly(22L);
        assertThat(toldCancelled).containsExactly(22L);
        assertThat(store.lookupByClOrdId("CXL-B")).isEqualTo(22L);
        assertThat(ctx.suspendedEndClaim()).isEqualTo(MutableOrderContext.END_BY_CLIENT);
    }

    @Test
    @DisplayName("T-0543: a shard that throws at the end leaves the order unchanged, and the failure is the caller's")
    void aShardThatThrowsAtTheEndLeavesTheOrderUnchanged() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        List<Long> ended = new ArrayList<>();
        blocks.suspendedExpiry(ctx -> { }, ended::add);
        MutableOrderContext ctx = suspendedInStore(23L, "CL-23");
        shard1.refusedText = "a ClOrdID longer than 64 characters";

        assertThatIllegalArgumentException().isThrownBy(() -> blocks.endCancelled(ctx, "CXL-A", store, sink))
                .withMessage("a ClOrdID longer than 64 characters");

        assertThat(ctx.isCancelRequested()).isFalse();
        assertThat(ended).isEmpty();
        assertThat(toldCancelled).isEmpty();
        assertThat(ctx.clOrdId()).isEqualTo("CL-23");
        assertThat(store.lookupByClOrdId("CL-23")).isEqualTo(23L);
        assertThat(store.lookupByClOrdId("CXL-A")).isNull();
        assertThat(ctx.suspendedEndClaim()).as("T-0587 review: the claim is given back")
                .isEqualTo(MutableOrderContext.END_UNCLAIMED);
    }

    @Test
    @DisplayName("T-0587 review: a cancel of a suspended order whose end the venue's sweep has claimed sends nothing, "
            + "keeps the order's ClOrdID and is refused as too late")
    void aCancelThatFindsTheVenuesClaimSendsNothing() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        List<Long> ended = new ArrayList<>();
        blocks.suspendedExpiry(ctx -> { }, ended::add);
        MutableOrderContext ctx = suspendedInStore(24L, "CL-24");
        assertThat(ctx.claimSuspendedEnd(MutableOrderContext.END_BY_VENUE)).isTrue();

        assertThat(blocks.endCancelled(ctx, "CXL-A", store, sink)).as("none is due").isTrue();
        ctx.setCancelRequested(true); // the sweep's end is taken
        assertThat(blocks.endCancelled(ctx, "CXL-B", store, sink)).isTrue();

        assertThat(shard1.ends).isEmpty();
        assertThat(rejects).containsExactly("CANCEL:Order already terminal", "CANCEL:Order already terminal");
        assertThat(toldCancelled).isEmpty();
        assertThat(ended).isEmpty();
        assertThat(ctx.clOrdId()).isEqualTo("CL-24");
        assertThat(store.lookupByClOrdId("CXL-A")).as("not a used ClOrdID").isNull();
        assertThat(store.lookupByClOrdId("CXL-B")).isNull();
    }

    @Test
    @DisplayName("T-0587 review: a client's cancel and the sweep's end of the same suspended order at once send one "
            + "end; the loser changes nothing")
    void aClientCancelAndTheSweepsEndAtOnceSendOneEnd() throws Exception {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        List<Long> sweepEnds = Collections.synchronizedList(new ArrayList<>());
        BlockSweep sweep = new BlockSweep(new LogBlocks(), store, (session, instrument, order) -> true,
                (instrument, order) -> sweepEnds.add(order), System::nanoTime);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int clientWins = 0;
        try {
            for (long id = 1_000L; id < 1_300L; id++) {
                MutableOrderContext ctx = suspendedInStore(id, "CL-" + id);
                ctx.markSuspendedEntrySent();
                String cancel = "CXL-" + id;
                CyclicBarrier start = new CyclicBarrier(2);
                Future<?> client = pool.submit(() -> {
                    start.await();
                    return blocks.endCancelled(ctx, cancel, store, sink);
                });
                Future<?> venue = pool.submit(() -> {
                    start.await();
                    return sweep.endSuspended(1);
                });
                client.get(10, TimeUnit.SECONDS);
                venue.get(10, TimeUnit.SECONDS);
                final long orderId = id;
                long byClient = shard1.ends.stream().filter(e -> e.orderId() == orderId).count();
                long byVenue = sweepEnds.stream().filter(e -> e == orderId).count();
                assertThat(byClient + byVenue).as("order %d: one end", id).isEqualTo(1L);
                if (byClient == 1L) {
                    clientWins++;
                    assertThat(ctx.clOrdId()).isEqualTo(cancel);
                } else {
                    assertThat(ctx.clOrdId()).as("the loser's ClOrdID is not the order's").isEqualTo("CL-" + id);
                    assertThat(store.lookupByClOrdId(cancel)).as("nor a used one").isNull();
                }
                store.remove(id);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(clientWins + sweepEnds.size()).isEqualTo(300);
    }

    @Test
    @DisplayName("T-0543: with no dispatcher a suspended order's cancel marks and renames it, and tells both")
    void withNoDispatcherACancelMarksTheOrder() {
        NewOrderBlocks unwired = new NewOrderBlocks();
        List<Long> ended = new ArrayList<>();
        unwired.suspendedExpiry(ctx -> { }, ended::add);
        MutableOrderContext ctx = suspendedInStore(21L, "CL-21");

        assertThat(unwired.endCancelled(ctx, "CXL-A", store, sink)).isTrue();

        assertThat(ctx.isCancelRequested()).isTrue();
        assertThat(ended).containsExactly(21L);
        assertThat(toldCancelled).containsExactly(21L);
        assertThat(store.lookupByClOrdId("CXL-A")).isEqualTo(21L);
    }

    @Test
    @DisplayName("T-0543: a replace that names no peg field has the order's peg values in its block")
    void aReplaceWithNoPegFieldKeepsTheOrdersPegValues() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        MutableOrderContext original = context(pegged(11L, "CL-11", (byte) 2, 3, 110_0000L));
        OrderContext asTheCommandHasIt = pegged(11L, "CL-12", (byte) 0, 0, 0L);

        assertThat(blocks.makeReplace(asTheCommandHasIt, original, request(null, null, false), "SENDER", true))
                .isTrue();
        blocks.acceptedReplace(11L, 0L);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL_REPLACE, 1, 11L))).isTrue();

        ClientBlock.Order read = decode(shard0.sent.get(0));
        assertThat(read.order()).as("the replace's terms, with the order's peg values")
                .isEqualTo(pegged(11L, "CL-12", (byte) 2, 3, 110_0000L));
        assertThat(read.order()).as("it differs from the replacement context in its peg fields only")
                .usingRecursiveComparison().ignoringFields("pegType", "pegOffset", "pegLimitPrice")
                .isEqualTo(asTheCommandHasIt);
        assertThat(read.order().pegType()).isNotEqualTo(asTheCommandHasIt.pegType());
        assertThat(asTheCommandHasIt).as("the replacement context that the command is built from is untouched")
                .isEqualTo(pegged(11L, "CL-12", (byte) 0, 0, 0L));
    }

    @Test
    @DisplayName("T-0543: a replace that names a peg field has the replace's peg values in its block")
    void aReplaceWithAPegFieldHasTheReplacesPegValues() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        MutableOrderContext original = context(pegged(11L, "CL-11", (byte) 2, 3, 110_0000L));
        OrderContext replacement = pegged(11L, "CL-12", (byte) 2, 4, 120_0000L);

        assertThat(blocks.makeReplace(replacement, original, request(null, null, true), "SENDER", true)).isTrue();
        blocks.acceptedReplace(11L, 0L);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL_REPLACE, 1, 11L))).isTrue();

        assertThat(decode(shard0.sent.get(0)).order()).isEqualTo(replacement);
    }

    @Test
    @DisplayName("T-0543: a replace's block has the replace's account or else the order's, and its ExecInst text only "
            + "when a replace may change it and sent one")
    void aReplacesBlockHasTheAccountAndTheExecInstTextThatApply() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        OrderContext order = order(11L, "CL-12", 1, ExecInstFlags.PDI);
        MutableOrderContext original = new MutableOrderContext(order(11L, "CL-11", 1, ExecInstFlags.PDI), "AAPL",
                "ACC-ORDER", "SENDER");

        ClientBlock.Order kept = sentReplace(blocks, order, original, request(null, "6", true), false);
        assertThat(kept.account()).as("the order's: the replace sends none").isEqualTo("ACC-ORDER");
        assertThat(kept.execInstText()).as("a replace may not change it: its text is not the order's").isNull();
        assertThat(kept.order().execInst()).as("the flags are the applied ones").isEqualTo(ExecInstFlags.PDI);

        ClientBlock.Order changed = sentReplace(blocks, order, original, request("ACC-REPLACE", "6", true), true);
        assertThat(changed.account()).isEqualTo("ACC-REPLACE");
        assertThat(changed.execInstText()).isEqualTo("6");

        ClientBlock.Order silent = sentReplace(blocks, order, original, request(null, null, true), true);
        assertThat(silent.execInstText()).as("the replace sent none").isNull();
        assertThat(silent.order().execInst()).isEqualTo(ExecInstFlags.PDI);
    }

    /// Makes, accepts and dispatches a replace of order 11, and gives the block that the shard got.
    private ClientBlock.Order sentReplace(final NewOrderBlocks blocks, final OrderContext order,
            final MutableOrderContext original, final OeCancelReplaceView request, final boolean execInstChanges) {
        assertThat(blocks.makeReplace(order, original, request, "SENDER", execInstChanges)).isTrue();
        blocks.acceptedReplace(order.orderId(), 0L);
        assertThat(blocks.dispatch(dispatcher, command(CommandType.CANCEL_REPLACE, 1, order.orderId()))).isTrue();
        return decode(shard0.sent.get(shard0.sent.size() - 1));
    }

    /// Makes the block of a replace of an order whose context has the replacement's own peg values.
    private static boolean replace(final NewOrderBlocks blocks, final OrderContext order,
            final @Nullable String account, final @Nullable String execInst) {
        return blocks.makeReplace(order, context(order), request(account, execInst, true), "SENDER", true);
    }

    /// A replace request with the account and `ExecInst` given (`null`: not sent), which names a peg
    /// field or none.
    private static OeCancelReplaceView request(final @Nullable String account, final @Nullable String execInst,
            final boolean pegSent) {
        OeCancelReplaceView view = mock(OeCancelReplaceView.class);
        when(view.hasAccount()).thenReturn(account != null);
        when(view.account()).thenReturn(account != null ? account : "");
        when(view.hasExecInst()).thenReturn(execInst != null);
        when(view.rawExecInst()).thenReturn(execInst != null ? execInst : "");
        when(view.hasPegOffset()).thenReturn(pegSent);
        return view;
    }

    private static OrderContext pegged(final long orderId, final String clOrdId, final byte pegType,
            final int pegOffset, final long pegLimitPrice) {
        return new OrderContext(orderId, clOrdId, 1, 7, 1, 2, 1, 100_0000L, 100L, 0L, 0L, 1, 1, 0L, 5L,
                null, 0L, pegType, pegOffset, pegLimitPrice, 0);
    }

    @Test
    @DisplayName("T-0543: the expiry tracker is told of a suspended order only when its entry was sent")
    void sendSuspendedTellsTheTrackerOnlyWhenTheEntryWasSent() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        List<MutableOrderContext> accepted = new ArrayList<>();
        blocks.suspendedExpiry(accepted::add, orderId -> { });
        OrderContext sentOrder = order(21L, "CL-21", 1, ExecInstFlags.SUSPEND);
        MutableOrderContext sent = context(sentOrder);
        assertThat(blocks.make(sentOrder, null, "SENDER", "S")).isTrue();
        assertThat(blocks.sendSuspended(sent, 0L, sink)).isTrue();
        assertThat(accepted).containsExactly(sent);

        OrderContext lostOrder = order(22L, "CL-22", 1, ExecInstFlags.SUSPEND);
        MutableOrderContext lost = context(lostOrder);
        store.put(lost);
        assertThat(blocks.make(lostOrder, null, "SENDER", "S")).isTrue();
        shard0.closed = true;
        assertThat(blocks.sendSuspended(lost, 0L, sink)).isFalse();

        assertThat(accepted).as("the order that was dropped and refused is not followed").containsExactly(sent);
        assertThat(rejects).hasSize(1);
    }

    @Test
    @DisplayName("T-0587 review: a suspended order is marked as sent, then the sweep's check is told of it, only "
            + "when its entry was dispatched")
    void sendSuspendedMarksTheEntryThenTellsTheSweep() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        blocks.via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        List<Boolean> markedWhenTold = new ArrayList<>();
        blocks.afterSuspendedSent(ctx -> markedWhenTold.add(ctx.isSuspendedEntrySent()));
        OrderContext sentOrder = order(31L, "CL-31", 1, ExecInstFlags.SUSPEND);
        MutableOrderContext sent = context(sentOrder);
        assertThat(blocks.make(sentOrder, null, "SENDER", "S")).isTrue();
        assertThat(blocks.sendSuspended(sent, 0L, sink)).isTrue();
        assertThat(markedWhenTold).containsExactly(true);

        OrderContext lostOrder = order(32L, "CL-32", 1, ExecInstFlags.SUSPEND);
        MutableOrderContext lost = context(lostOrder);
        store.put(lost);
        assertThat(blocks.make(lostOrder, null, "SENDER", "S")).isTrue();
        shard0.closed = true;
        assertThat(blocks.sendSuspended(lost, 0L, sink)).isFalse();
        assertThat(lost.isSuspendedEntrySent()).isFalse();
        assertThat(markedWhenTold).as("not told of an entry not dispatched").containsExactly(true);
    }

    @Test
    @DisplayName("T-0543: named gives a cancel's command the cancel's own ClOrdID when the command can take one")
    void namedGivesACommandThatCanTakeOneTheCancelsClOrdId() {
        NamedCommand cancel = new NamedCommand(CommandType.CANCEL.wireValue(), 1, 7, 11L);
        assertThat(cancel.clOrdId()).as("as the factory built it").isEmpty();

        MatchingCommand named = NewOrderBlocks.named(cancel, "CXL-11");

        assertThat(named).isSameAs(cancel);
        assertThat(named.clOrdId()).isEqualTo("CXL-11");
        assertThat(named.orderId()).isEqualTo(11L);
        assertThat(named.commandType()).isEqualTo(CommandType.CANCEL.wireValue());
    }

    @Test
    @DisplayName("T-0543: named leaves a command that cannot take a ClOrdID as it is")
    void namedLeavesACommandThatCannotTakeOneAsItIs() {
        MatchingCommand cancel = command(CommandType.CANCEL, 1, 11L);

        MatchingCommand named = NewOrderBlocks.named(cancel, "CXL-11");

        assertThat(named).isSameAs(cancel);
        assertThat(named.clOrdId()).isEmpty();
    }

    @Test
    @DisplayName("T-0543: a named cancel is dispatched with its ClOrdID and the client's sequence number, alone")
    void aNamedCancelIsDispatchedWithItsClOrdId() {
        NewOrderBlocks blocks = new NewOrderBlocks();
        assertThat(blocks.make(order(11L, "CL-11", 1, 0), null, "SENDER", null)).isTrue();
        blocks.accepted(11L, 0L);
        blocks.clientSequence(47L);

        assertThat(blocks.dispatch(dispatcher, NewOrderBlocks.named(
                new NamedCommand(CommandType.CANCEL.wireValue(), 1, 7, 11L), "CXL-11"))).isTrue();

        assertThat(shard0.sent).as("the new order's block is not the cancel's").isEmpty();
        assertThat(shard0.plain).hasSize(1);
        assertThat(shard0.plain.get(0).clOrdId()).isEqualTo("CXL-11");
        assertThat(shard0.plainSequences).containsExactly(47L);
    }

    private static MutableOrderContext context(final OrderContext order) {
        return new MutableOrderContext(order, "AAPL", null, "SENDER");
    }

    private static ClientBlock.Order decode(final byte[] bytes) {
        return ClientBlock.decode(bytes, 0, bytes.length);
    }

    private static OrderContext order(final long orderId, final String clOrdId, final int instrumentId,
            final int execInst) {
        return new OrderContext(orderId, clOrdId, instrumentId, 7, 1, 2, 1, 100_0000L, 100L, 0L, 0L, 1, 1, 0L, 5L,
                null, 0L, (byte) 0, 0, 0L, execInst);
    }

    private static MatchingCommand command(final CommandType type, final int instrumentId, final long orderId) {
        return new SessionDispatcherTest.StubMatchingCommand(type.wireValue(), instrumentId, 7, orderId);
    }

    /// A command whose `ClOrdID` can be set after it is built, as the venue's mutable command.
    static final class NamedCommand extends SessionDispatcherTest.StubMatchingCommand
            implements ClOrdIdWriter {
        private String name = "";

        NamedCommand(final int commandType, final int instrumentId, final int sessionId, final long orderId) {
            super(commandType, instrumentId, sessionId, orderId);
        }

        @Override
        public void setClOrdId(final String clOrdId) {
            this.name = clOrdId;
        }

        @Override
        public String clOrdId() {
            return name;
        }
    }

    /// A suspended order's end, as a transport was given it.
    ///
    /// @param instrumentId the order's instrument
    /// @param orderId the order
    /// @param reason the reason
    /// @param clOrdId the `ClOrdID` of the client's cancel; empty for an expiry
    /// @param clientSequence the client's sequence number
    record End(int instrumentId, long orderId, int reason, String clOrdId, long clientSequence) {
    }

    /// A session's logon or logoff entry, as a transport was given it.
    ///
    /// @param logon whether it is a logon
    /// @param sessionNumber the session's number
    /// @param senderCompId the session's CompID
    /// @param clientSequence the client's sequence number
    record SessionEntry(boolean logon, int sessionNumber, String senderCompId, long clientSequence) {
    }

    /// A shard's transport that keeps the blocks it is given, as a matching cluster's does, and the
    /// client's sequence number of each entry (T-0543).
    static final class BlockTransport implements Transport<MatchingCommand, MatchingEvent> {
        final List<MatchingCommand> plain = new ArrayList<>();
        final List<Long> plainSequences = new ArrayList<>();
        /// The client's sequence number of every command, with a block or without, in order.
        final List<Long> commandSequences = new ArrayList<>();
        final List<byte[]> sent = new ArrayList<>();
        final List<MatchingCommand> sentCommands = new ArrayList<>();
        final List<Long> sentSequences = new ArrayList<>();
        final List<byte[]> suspended = new ArrayList<>();
        final List<Long> suspendedSequences = new ArrayList<>();
        final List<End> ends = new ArrayList<>();
        final List<SessionEntry> sessions = new ArrayList<>();
        /// Everything given to this transport, in order: `command:<type>`, `block:<type>`,
        /// `suspended`, `end`, `logon` or `logoff`.
        final List<String> order = new ArrayList<>();
        boolean closed;
        /// When set, a suspended order's end is refused with an exception of this text, as a
        /// transport refuses a `ClOrdID` that it cannot hold.
        @Nullable String refusedText;

        @Override
        public boolean send(final MatchingCommand command) {
            return send(command, 0L);
        }

        @Override
        public boolean send(final MatchingCommand command, final long clientSequence) {
            plain.add(command);
            plainSequences.add(clientSequence);
            commandSequences.add(clientSequence);
            order.add("command:" + command.commandType());
            return !closed;
        }

        @Override
        public boolean send(final MatchingCommand command, final ClientBlock block) {
            return send(command, block, 0L);
        }

        @Override
        public boolean send(final MatchingCommand command, final ClientBlock block, final long clientSequence) {
            sent.add(Arrays.copyOf(block.bytes(), block.length()));
            sentCommands.add(command);
            sentSequences.add(clientSequence);
            commandSequences.add(clientSequence);
            order.add("block:" + command.commandType());
            return !closed;
        }

        @Override
        public boolean sendSuspended(final int instrumentId, final ClientBlock block) {
            return sendSuspended(instrumentId, block, 0L);
        }

        @Override
        public boolean sendSuspended(final int instrumentId, final ClientBlock block, final long clientSequence) {
            if (closed) {
                return false;
            }
            suspended.add(Arrays.copyOf(block.bytes(), block.length()));
            suspendedSequences.add(clientSequence);
            order.add("suspended");
            return true;
        }

        @Override
        public boolean sendSuspendedEnd(final int instrumentId, final long orderId, final int reason,
                final CharSequence clOrdId, final long clientSequence) {
            String refusal = refusedText;
            if (refusal != null) {
                throw new IllegalArgumentException(refusal);
            }
            if (closed) {
                return false;
            }
            ends.add(new End(instrumentId, orderId, reason, clOrdId.toString(), clientSequence));
            order.add("end");
            return true;
        }

        @Override
        public boolean sendSession(final boolean logon, final int sessionNumber, final CharSequence senderCompId,
                final long clientSequence) {
            if (closed) {
                return false;
            }
            sessions.add(new SessionEntry(logon, sessionNumber, senderCompId.toString(), clientSequence));
            order.add(logon ? "logon" : "logoff");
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
