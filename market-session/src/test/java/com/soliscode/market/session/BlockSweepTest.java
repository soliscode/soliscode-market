/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0587 (ADR 059, section 3): the second sweep of the gateway's own orders.
@Tag("unit")
class BlockSweepTest {

    private static final int SESSION = 3;
    private static final int FIRM = 7;
    private static final int ACCOUNT = 11;

    private final LogBlocks blocks = new LogBlocks();
    private final OrderContextStore store = new OrderContextStore();
    private final List<Long> cancels = new ArrayList<>();
    private final List<Long> ends = new ArrayList<>();
    private final List<Long> endedListener = new ArrayList<>();
    private final AtomicBoolean queueFull = new AtomicBoolean();
    private final AtomicLong now = new AtomicLong(1_000L);
    private BlockSweep sweep;

    @BeforeEach
    void setUp() {
        sweep = new BlockSweep(blocks, store, (sessionId, instrumentId, orderId) -> {
            if (queueFull.get()) {
                return false;
            }
            cancels.add(orderId);
            return true;
        }, (instrumentId, orderId) -> {
            if (queueFull.get()) {
                return false;
            }
            ends.add(orderId);
            return true;
        }, now::get);
        sweep.setSuspendedEnded(endedListener::add);
    }

    private MutableOrderContext order(final long orderId) {
        MutableOrderContext ctx = new MutableOrderContext(new OrderContext(orderId, "ORD-" + orderId, 1, SESSION,
                0, 0, 0, 10_000L, 100L, 0L, 0L, ACCOUNT, FIRM, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null);
        store.put(ctx);
        return ctx;
    }

    /// A suspended order whose entry was dispatched, as the order-entry thread leaves it.
    private MutableOrderContext suspended(final long orderId) {
        MutableOrderContext ctx = order(orderId);
        ctx.markSuspended();
        ctx.markSuspendedEntrySent();
        return ctx;
    }

    private static MatchingEvent event(final long orderId, final ExecType execType, final long leaves) {
        return new MatchingEvent() {
            @Override public int eventType()            { return 1; }
            @Override public long orderId()             { return orderId; }
            @Override public int execType()             { return execType.wireValue(); }
            @Override public long fillPrice()           { return 0L; }
            @Override public long fillQuantity()        { return 0L; }
            @Override public long leavesQuantity()      { return leaves; }
            @Override public long cumulativeQuantity()  { return 0L; }
            @Override public long eventSeqNo()          { return 0L; }
            @Override public long receiptTimestampNs()  { return 0L; }
            @Override public long executionTimestampNs(){ return 0L; }
            @Override public String clOrdId()           { return ""; }
        };
    }

    @Test
    void anOrderAcceptedAfterAKillSwitchInItsShardIsCancelled() {
        blocks.killSwitch(1, KillSwitchScope.ACCOUNT, ACCOUNT, true, 100L);
        MutableOrderContext ctx = order(1L);
        sweep.onAccepted(ctx, 1, 101L);
        assertThat(cancels).containsExactly(1L);
        assertThat(ctx.cancelText()).isEqualTo(BlockSweep.KILL_SWITCH_TEXT);
        sweep.onAccepted(ctx, 1, 101L);
        assertThat(cancels).as("once").containsExactly(1L);
    }

    @Test
    void sessionAndFirmKillSwitchesSweepToo() {
        blocks.killSwitch(0, KillSwitchScope.SESSION, SESSION, true, 10L);
        sweep.onAccepted(order(1L), 0, 11L);
        blocks.killSwitch(0, KillSwitchScope.SESSION, SESSION, false, 12L);
        blocks.killSwitch(0, KillSwitchScope.FIRM, FIRM, true, 13L);
        sweep.onAccepted(order(2L), 0, 14L);
        assertThat(cancels).containsExactly(1L, 2L);
    }

    @Test
    void anOrderAcceptedBeforeTheBlockOrInAnotherShardIsNot() {
        blocks.killSwitch(1, KillSwitchScope.FIRM, FIRM, true, 100L);
        sweep.onAccepted(order(1L), 1, 99L);
        sweep.onAccepted(order(2L), 0, 500L);
        assertThat(cancels).isEmpty();
        assertThat(sweep.sweeping()).isZero();
    }

    @Test
    void anOrderAcceptedAfterTheReleaseIsNot() {
        blocks.killSwitch(1, KillSwitchScope.FIRM, FIRM, true, 100L);
        blocks.killSwitch(1, KillSwitchScope.FIRM, FIRM, false, 110L);
        sweep.onAccepted(order(1L), 1, 120L);
        assertThat(cancels).isEmpty();
    }

    @Test
    void aFirmRefusingNewOrdersSweepsWithTheBreachLevelText() {
        blocks.breach(2, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.THROTTLE, 5L, 0L, 0L, 50L);
        MutableOrderContext throttled = order(1L);
        sweep.onAccepted(throttled, 2, 60L);
        assertThat(cancels).as("a throttle does not refuse new orders").isEmpty();

        blocks.breach(2, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 3L, BreachAction.HALT, 0L, 0L, 0L, 70L);
        MutableOrderContext halted = order(2L);
        sweep.onAccepted(halted, 2, 71L);
        assertThat(cancels).containsExactly(2L);
        assertThat(halted.cancelText()).isEqualTo(BlockSweep.BREACH_LEVEL_TEXT);
    }

    @Test
    void aCancelNotDispatchedIsTriedAgainUntilSent() {
        blocks.killSwitch(0, KillSwitchScope.FIRM, FIRM, true, 10L);
        queueFull.set(true);
        sweep.onAccepted(order(1L), 0, 11L);
        assertThat(cancels).isEmpty();

        sweep.retryDue();
        assertThat(cancels).as("not before the pause").isEmpty();
        queueFull.set(false);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(cancels).containsExactly(1L);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(cancels).as("sent once").containsExactly(1L);
    }

    @Test
    void aKeptCancelIsDroppedWhenTheShardReleasesTheTargetOrTheOrderCloses() {
        blocks.killSwitch(0, KillSwitchScope.FIRM, FIRM, true, 10L);
        queueFull.set(true);
        sweep.onAccepted(order(1L), 0, 11L);
        MutableOrderContext closing = order(2L);
        sweep.onAccepted(closing, 0, 12L);
        sweep.onEvent(event(2L, ExecType.FILL, 0L), null);
        blocks.killSwitch(0, KillSwitchScope.FIRM, FIRM, false, 20L);
        blocks.killSwitch(0, KillSwitchScope.FIRM, FIRM, true, 30L); // a new block, after the order
        queueFull.set(false);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(cancels).isEmpty();
        assertThat(sweep.sweeping()).isZero();
    }

    @Test
    void aRefusedCancelWithAReplaceOutstandingIsSentAgainWhenTheReplaceIsAnswered() {
        blocks.breach(0, FIRM, BreachLimit.FIRM_RESTING_ORDERS, 1L, BreachAction.REJECT_NEW, 0L, 0L, 0L, 10L);
        MutableOrderContext ctx = order(1L);
        sweep.onAccepted(ctx, 0, 11L);
        ctx.beginRequest(true, "RPL-1");
        sweep.onRefusal(1L, true, ctx);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(cancels).as("waits for the replace's answer").containsExactly(1L);

        sweep.onEvent(event(1L, ExecType.REPLACE, 100L), ctx);
        assertThat(cancels).containsExactly(1L, 1L);
    }

    @Test
    void aRefusedCancelWhoseReplaceWasRefusedIsSentAgain() {
        blocks.killSwitch(0, KillSwitchScope.ACCOUNT, ACCOUNT, true, 10L);
        MutableOrderContext ctx = order(1L);
        sweep.onAccepted(ctx, 0, 11L);
        ctx.beginRequest(true, "RPL-1");
        sweep.onRefusal(1L, true, ctx);
        sweep.onReplaceAnswered(1L);
        assertThat(cancels).containsExactly(1L, 1L);
    }

    @Test
    void aRefusedCancelWithoutAReplaceIsTriedAgainLaterAndAClosedOrderIsForgotten() {
        blocks.killSwitch(0, KillSwitchScope.ACCOUNT, ACCOUNT, true, 10L);
        MutableOrderContext ctx = order(1L);
        sweep.onAccepted(ctx, 0, 11L);
        sweep.onRefusal(1L, true, ctx);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(cancels).containsExactly(1L, 1L);
        sweep.onRefusal(1L, false, ctx);
        assertThat(sweep.sweeping()).isZero();
    }

    @Test
    void aRefusalOfACancelTheSweepDidNotSendOrIsNotWaitingForChangesNothing() {
        sweep.onRefusal(5L, true, null);
        blocks.killSwitch(0, KillSwitchScope.ACCOUNT, ACCOUNT, true, 10L);
        queueFull.set(true);
        MutableOrderContext kept = order(1L);
        sweep.onAccepted(kept, 0, 11L); // kept to retry: not sent
        sweep.onRefusal(1L, true, kept);
        assertThat(sweep.sweptOrders()).containsExactly(1L);
        queueFull.set(false);
        MutableOrderContext gone = order(2L);
        sweep.onAccepted(gone, 0, 12L);
        sweep.onRefusal(2L, true, null);
        assertThat(sweep.sweptOrders()).as("no context: forgotten").containsExactly(1L);
    }

    @Test
    void aRetryLeavesWhatIsNotDueAndWhatWaitsForAReplace() {
        blocks.killSwitch(0, KillSwitchScope.ACCOUNT, ACCOUNT, true, 10L);
        MutableOrderContext waiting = order(1L);
        sweep.onAccepted(waiting, 0, 11L);
        waiting.beginRequest(true, "RPL-1");
        sweep.onRefusal(1L, true, waiting); // waits for the replace
        queueFull.set(true);
        sweep.onAccepted(order(2L), 0, 12L); // due at +100 ms
        now.addAndGet(50_000_000L);
        sweep.onAccepted(order(3L), 0, 13L); // due at +150 ms
        queueFull.set(false);
        now.addAndGet(60_000_000L);
        sweep.retryDue();
        assertThat(cancels).containsExactly(1L, 2L);
        now.addAndGet(60_000_000L);
        sweep.retryDue();
        assertThat(cancels).containsExactly(1L, 2L, 3L);
    }

    @Test
    void aCancelledOrderIsNoLongerSwept() {
        blocks.killSwitch(0, KillSwitchScope.ACCOUNT, ACCOUNT, true, 10L);
        MutableOrderContext ctx = order(1L);
        sweep.onAccepted(ctx, 0, 11L);
        assertThat(sweep.sweptOrders()).containsExactly(1L);
        sweep.onEvent(event(1L, ExecType.CANCELLED, 0L), ctx);
        assertThat(sweep.sweeping()).isZero();
    }

    @Test
    void suspendedOrdersOfTheFirmAreEnded() {
        MutableOrderContext suspended = suspended(1L);
        MutableOrderContext live = order(2L);
        MutableOrderContext other = new MutableOrderContext(new OrderContext(3L, "ORD-3", 1, SESSION,
                0, 0, 0, 10_000L, 100L, 0L, 0L, ACCOUNT, 8, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null);
        other.markSuspended();
        other.markSuspendedEntrySent();
        store.put(other);

        assertThat(sweep.endSuspended(FIRM)).isEqualTo(1);
        assertThat(ends).containsExactly(1L);
        assertThat(endedListener).containsExactly(1L);
        assertThat(suspended.isCancelRequested()).isTrue();
        assertThat(suspended.cancelText()).isEqualTo(BlockSweep.BREACH_LEVEL_TEXT);
        assertThat(live.isCancelRequested()).isFalse();
        assertThat(sweep.endSuspended(FIRM)).as("ended once").isZero();
    }

    @Test
    void aSuspendedOrderTheSweepEndsIsClosedAndItsCountsReleasedOnce() {
        OpenOrderTrackers sessions = new OpenOrderTrackers(0L);
        FirmOpenOrderTracker firms = new FirmOpenOrderTracker(null);
        RestingOrderCounts resting = new RestingOrderCounts(10, 10, 10);
        ExposureReleaseHandler release = new ExposureReleaseHandler(sessions, firms, resting);
        List<Long> released = new ArrayList<>();
        sweep.setSuspendedReleased(orderId -> {
            released.add(orderId);
            release.releaseOrder(orderId);
        });
        MutableOrderContext suspended = suspended(1L);
        sessions.tryAddOrder(SESSION, 1L, 1_000_000L);
        firms.tryAddOrder(FIRM, 1L, 1_000_000L);
        resting.tryAdd(1L, SESSION, FIRM);
        sessions.tryAddOrder(SESSION, 2L, 500L);
        firms.tryAddOrder(FIRM, 2L, 500L);
        resting.tryAdd(2L, SESSION, FIRM);
        order(2L);
        blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.CANCEL_ALL, 0L, 0L, 0L, 10L);

        assertThat(sweep.endSuspended(FIRM)).isEqualTo(1);
        assertThat(suspended.closedStatus()).isEqualTo(MutableOrderContext.CLOSED_CANCELLED);
        assertThat(store.closedContexts()).isEqualTo(1);
        assertThat(firms.exposureOf(FIRM)).isEqualTo(500L);
        assertThat(sessions.exposureOf(SESSION)).isEqualTo(500L);
        assertThat(resting.countOfFirm(FIRM)).isEqualTo(1);
        assertThat(resting.countOfSession(SESSION)).isEqualTo(1);

        // A second end, by the scan, the order-entry thread's check or a read-back, does nothing.
        assertThat(sweep.endSuspended(FIRM)).isZero();
        sweep.onSuspendedSent(suspended);
        assertThat(sweep.sweepReadBack(1L, 0, 1L)).isFalse();
        assertThat(ends).containsExactly(1L);
        assertThat(released).containsExactly(1L);
        assertThat(store.closedContexts()).isEqualTo(1);
    }

    @Test
    void aSuspendedOrdersEndNotTakenIsTriedAgainWhileTheFirmIsCancelling() {
        blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.CANCEL_ALL, 0L, 0L, 0L, 10L);
        MutableOrderContext ctx = suspended(1L);
        queueFull.set(true);
        assertThat(sweep.endSuspended(FIRM)).isZero();
        assertThat(ctx.suspendedEndClaim()).as("T-0587 review: an end not taken gives its claim back")
                .isEqualTo(MutableOrderContext.END_UNCLAIMED);
        queueFull.set(false);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(ends).containsExactly(1L);
        assertThat(ctx.suspendedEndClaim()).isEqualTo(MutableOrderContext.END_BY_VENUE);
    }

    @Test
    void aSuspendedOrderWhoseEndTheClientHasClaimedIsLeftToTheClientUnlessItsEndFails() {
        blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.CANCEL_ALL, 0L, 0L, 0L, 10L);
        MutableOrderContext taken = suspended(1L);
        MutableOrderContext failed = suspended(2L);
        assertThat(taken.claimSuspendedEnd(MutableOrderContext.END_BY_CLIENT)).isTrue();
        assertThat(failed.claimSuspendedEnd(MutableOrderContext.END_BY_CLIENT)).isTrue();

        assertThat(sweep.endSuspended(FIRM)).as("the client's cancels are ending them").isZero();
        assertThat(ends).isEmpty();
        assertThat(taken.closedStatus()).isEqualTo((char) 0);

        taken.setCancelRequested(true); // the client's end was taken
        failed.releaseSuspendedEnd(MutableOrderContext.END_BY_CLIENT); // the client's end was not
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(ends).as("the sweep ends the one whose client's end failed").containsExactly(2L);
        assertThat(failed.closedStatus()).isEqualTo(MutableOrderContext.CLOSED_CANCELLED);
        assertThat(taken.closedStatus()).isEqualTo((char) 0);
    }

    @Test
    void aSuspendedOrdersEndIsNotTriedAgainOnceTheOrderEndedOrClosed() {
        blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.HALT, 0L, 0L, 0L, 10L);
        for (long id = 1L; id <= 3L; id++) {
            suspended(id);
        }
        queueFull.set(true);
        assertThat(sweep.endSuspended(FIRM)).isZero();
        queueFull.set(false);
        store.remove(1L);
        MutableOrderContext second = store.get(2L);
        assertThat(second).isNotNull();
        second.setCancelRequested(true); // its client's cancel ended it meanwhile
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(ends).containsExactly(3L);
    }

    @Test
    void aSuspendedOrdersEndIsNotTriedAgainOnceTheFirmIsReleased() {
        blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.HALT, 0L, 0L, 0L, 10L);
        suspended(1L);
        queueFull.set(true);
        assertThat(sweep.endSuspended(FIRM)).isZero();
        queueFull.set(false);
        blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.REJECT_NEW, 0L, 0L, 0L, 11L);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(ends).isEmpty();
    }

    @Test
    void aReadBackLeavesASuspendedOrderOfAFirmThatIsNotCancelling() {
        blocks.installBreach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE,
                new LogBlocks.Breach(1L, BreachAction.REJECT_NEW, 0L, 0L, 0L, 100L, 100L));
        MutableOrderContext suspended = order(1L);
        suspended.markSuspended();
        assertThat(sweep.sweepReadBack(1L, 0, 500L)).isFalse();
        assertThat(ends).isEmpty();
        assertThat(cancels).isEmpty();
    }

    @Test
    void aReadBackSweepsOrdersWhoseOriginIsAfterTheBlock() {
        blocks.installBlock(1, KillSwitchScope.FIRM, FIRM, 40L);
        order(1L);
        order(2L);
        assertThat(sweep.sweepReadBack(1L, 1, 41L)).isTrue();
        assertThat(sweep.sweepReadBack(2L, 1, 39L)).isFalse();
        assertThat(sweep.sweepReadBack(99L, 1, 50L)).as("not an order of this gateway").isFalse();
        assertThat(cancels).containsExactly(1L);
    }

    @Test
    void aReadBackEndsSuspendedOrdersOfACancellingFirmWhateverTheirOrigin() {
        blocks.installBreach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE,
                new LogBlocks.Breach(1L, BreachAction.CANCEL_ALL, 0L, 0L, 0L, 100L, 100L));
        MutableOrderContext suspended = order(1L);
        suspended.markSuspended();
        assertThat(sweep.sweepReadBack(1L, 0, 5L)).isTrue();
        assertThat(ends).containsExactly(1L);
        assertThat(cancels).isEmpty();
    }

    @Test
    void theScanLeavesASuspendedOrderWhoseEntryIsNotYetDispatchedToTheOrderEntryThreadsCheck() {
        // T-0587 review: the order passed step 0, the poller published cancel-all and scanned, and only
        // then was the order's entry dispatched.
        MutableOrderContext admitting = order(1L);
        admitting.markSuspended();
        blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.CANCEL_ALL, 0L, 0L, 0L, 10L);
        assertThat(sweep.endSuspended(FIRM)).as("its end would come before its entry").isZero();
        assertThat(ends).isEmpty();

        admitting.markSuspendedEntrySent();
        sweep.onSuspendedSent(admitting);
        assertThat(ends).containsExactly(1L);
        assertThat(endedListener).containsExactly(1L);
        assertThat(admitting.isCancelRequested()).isTrue();
        assertThat(admitting.cancelText()).isEqualTo(BlockSweep.BREACH_LEVEL_TEXT);

        assertThat(sweep.endSuspended(FIRM)).as("ended once").isZero();
        sweep.onSuspendedSent(admitting);
        assertThat(ends).containsExactly(1L);
    }

    @Test
    void theOrderEntryThreadsCheckEndsNothingTheScanEndedOrAFirmThatDoesNotCancel() {
        MutableOrderContext scanned = suspended(1L);
        blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.HALT, 0L, 0L, 0L, 10L);
        assertThat(sweep.endSuspended(FIRM)).isEqualTo(1);
        sweep.onSuspendedSent(scanned);
        assertThat(ends).as("both saw it: ended once").containsExactly(1L);

        blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.REJECT_NEW, 0L, 0L, 0L, 11L);
        sweep.onSuspendedSent(suspended(2L));
        MutableOrderContext noFirm = new MutableOrderContext(new OrderContext(3L, "ORD-3", 1, SESSION,
                0, 0, 0, 10_000L, 100L, 0L, 0L, ACCOUNT, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null);
        noFirm.markSuspended();
        sweep.onSuspendedSent(noFirm);
        assertThat(ends).containsExactly(1L);
    }

    @Test
    void theOrderEntryThreadsEndNotTakenIsTriedAgain() {
        blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.CANCEL_ALL, 0L, 0L, 0L, 10L);
        queueFull.set(true);
        sweep.onSuspendedSent(suspended(1L));
        assertThat(ends).isEmpty();
        queueFull.set(false);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(ends).containsExactly(1L);
    }

    @Test
    void aCancelNotDispatchedLeavesTheOrdersMarkerAsItWas() {
        // T-0587 review: CINB reads the marker as a cancel in flight.
        blocks.killSwitch(0, KillSwitchScope.FIRM, FIRM, true, 10L);
        queueFull.set(true);
        MutableOrderContext plain = order(1L);
        sweep.onAccepted(plain, 0, 11L);
        assertThat(plain.cancelText()).isNull();
        MutableOrderContext marked = order(2L);
        marked.setCancelText("CINB: no longer at best");
        sweep.onAccepted(marked, 0, 12L);
        assertThat(marked.cancelText()).isEqualTo("CINB: no longer at best");

        queueFull.set(false);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(cancels).containsExactlyInAnyOrder(1L, 2L);
        assertThat(plain.cancelText()).isEqualTo(BlockSweep.KILL_SWITCH_TEXT);
    }

    @Test
    void aKeptCancelDroppedAtAReleaseLeavesNoMarker() {
        blocks.killSwitch(0, KillSwitchScope.FIRM, FIRM, true, 10L);
        queueFull.set(true);
        MutableOrderContext ctx = order(1L);
        sweep.onAccepted(ctx, 0, 11L);
        blocks.killSwitch(0, KillSwitchScope.FIRM, FIRM, false, 20L);
        queueFull.set(false);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(cancels).isEmpty();
        assertThat(sweep.sweeping()).isZero();
        assertThat(ctx.cancelText()).isNull();
    }

    @Test
    void aRefusedCancelAbandonedAtAReleaseClearsTheSweepsMarker() {
        blocks.breach(0, FIRM, BreachLimit.FIRM_RESTING_ORDERS, 1L, BreachAction.REJECT_NEW, 0L, 0L, 0L, 10L);
        MutableOrderContext ctx = order(1L);
        sweep.onAccepted(ctx, 0, 11L);
        assertThat(ctx.cancelText()).isEqualTo(BlockSweep.BREACH_LEVEL_TEXT);
        sweep.onRefusal(1L, true, ctx); // a cancel freeze: tried again later
        blocks.breach(0, FIRM, BreachLimit.FIRM_RESTING_ORDERS, 0L, BreachAction.NONE, 0L, 0L, 0L, 20L);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(cancels).containsExactly(1L);
        assertThat(sweep.sweeping()).isZero();
        assertThat(ctx.cancelText()).as("no cancel of the sweep's is in flight").isNull();
    }

    @Test
    void aKeptCancelOfAnOrderGoneOrClosedMeanwhileIsForgotten() {
        blocks.killSwitch(0, KillSwitchScope.FIRM, FIRM, true, 10L);
        MutableOrderContext closed = order(1L);
        sweep.onAccepted(closed, 0, 11L);
        sweep.onRefusal(1L, true, closed);
        queueFull.set(true);
        sweep.onAccepted(order(2L), 0, 12L);
        queueFull.set(false);
        closed.setClosedStatus(MutableOrderContext.CLOSED_CANCELLED); // closed with no event to the sweep
        store.remove(2L);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(cancels).as("only the first send").containsExactly(1L);
        assertThat(sweep.sweeping()).isZero();
        assertThat(closed.cancelText()).as("a closed order's marker is its report's").isEqualTo(
                BlockSweep.KILL_SWITCH_TEXT);
    }

    @Test
    void aRefusedCancelAbandonedLeavesAnotherMarker() {
        blocks.killSwitch(0, KillSwitchScope.ACCOUNT, ACCOUNT, true, 10L);
        MutableOrderContext ctx = order(1L);
        sweep.onAccepted(ctx, 0, 11L);
        sweep.onRefusal(1L, true, ctx);
        ctx.setCancelText("CINB: no longer at best"); // another path's cancel since
        blocks.killSwitch(0, KillSwitchScope.ACCOUNT, ACCOUNT, false, 20L);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(ctx.cancelText()).isEqualTo("CINB: no longer at best");
    }

    @Test
    void aKeptCancelIsNotDroppedWhileTheFirmNeverStoppedRefusing() {
        // T-0587 review: exposure refuses from 10, the order lands at 15 and its cancel is kept, resting
        // orders refuse from 20, and exposure is released at 30: the firm never stopped refusing.
        blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.REJECT_NEW, 0L, 0L, 0L, 10L);
        queueFull.set(true);
        sweep.onAccepted(order(1L), 0, 15L);
        blocks.breach(0, FIRM, BreachLimit.FIRM_RESTING_ORDERS, 1L, BreachAction.REJECT_NEW, 0L, 0L, 0L, 20L);
        blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 0L, BreachAction.NONE, 0L, 0L, 0L, 30L);
        queueFull.set(false);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(cancels).containsExactly(1L);
    }

    @Test
    void forgetDropsEveryEntry() {
        blocks.killSwitch(0, KillSwitchScope.FIRM, FIRM, true, 10L);
        queueFull.set(true);
        sweep.onAccepted(order(1L), 0, 11L);
        sweep.forget();
        queueFull.set(false);
        now.addAndGet(200_000_000L);
        sweep.retryDue();
        assertThat(cancels).isEmpty();
    }
}
