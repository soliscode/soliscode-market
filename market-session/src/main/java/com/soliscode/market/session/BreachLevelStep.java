/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.LongSupplier;

import org.agrona.collections.Long2LongHashMap;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BreachAction;

/// T-0587 (ADR 059, section 5) — the breach-level part of Feature 020's step 0: one lookup of the
/// firm's derived state in [LogBlocks] beside the kill switch's.
///
/// - `reject-new` and `cancel-all`: a new order and a replace are refused ([#refusedText]); a cancel
///   goes through.
/// - `halt`: every request is refused, cancels included ([#haltedText]).
/// - `throttle`: a request that is not a cancel, less than the firm's gap after the firm's last
///   admitted one on this gateway, is refused ([#throttledText]). The time is the gateway's monotonic
///   clock, read once; the firm's last time is one long, set when a request is admitted
///   ([#admitted]), and put back as it was if the request then cannot be dispatched
///   ([#notDispatched]), so that its retry is not throttled by a request the venue never took.
/// - `alert`, or no level: nothing.
///
/// No allocation on the path: the firms' last times are in a primitive map sized up front (a firm's
/// first throttled request adds its key once); a refusal's text is made only when it is sent.
///
/// Thread safety: the order-entry thread only, as [PreTradeValidator]; the store is read lock-free.
public final class BreachLevelStep {

    /// The start of every breach-level refusal's text.
    public static final String TEXT_PREFIX = "Breach level: firm ";
    /// The firms whose last times fit before the map grows.
    private static final int FIRMS_PRESIZED = 1024;
    private static final long NEVER = Long.MIN_VALUE;

    private final LogBlocks blocks;
    private final Long2LongHashMap lastAdmitted = new Long2LongHashMap(FIRMS_PRESIZED, 0.65f, NEVER);
    private volatile LongSupplier clock = System::nanoTime;
    /// The firm and time of the throttled request being checked, until it is admitted; 0 for none.
    private int pendingFirm;
    private long pendingAt;
    /// The firm whose last time the request admitted last set, and that time before it; 0 for none.
    private int undoFirm;
    private long undoLast;

    /// Creates the step over a store.
    ///
    /// @param blocksArg the shards' records
    public BreachLevelStep(final LogBlocks blocksArg) {
        this.blocks = blocksArg;
    }

    /// Sets the monotonic clock (tests).
    ///
    /// @param clockArg the clock, in nanoseconds
    public void setClock(final LongSupplier clockArg) {
        this.clock = clockArg;
    }

    /// Checks a request of a firm.
    ///
    /// @param firmId the firm, 0 for none
    /// @param isCancel whether the request is a cancel
    /// @return `null` when it passes, else its refusal's text
    public @Nullable String check(final int firmId, final boolean isCancel) {
        pendingFirm = 0;
        undoFirm = 0;
        if (firmId == 0) {
            return null;
        }
        long state = blocks.view().firmState(firmId);
        if (state == 0L) {
            return null;
        }
        BreachAction action = LogBlocks.actionOf(state);
        if (action == BreachAction.HALT) {
            blocks.refused(action);
            return haltedText(firmId);
        }
        if (isCancel) {
            return null;
        }
        if (action.refusesNew()) {
            blocks.refused(action);
            return refusedText(firmId);
        }
        if (action == BreachAction.THROTTLE) {
            return throttle(firmId, LogBlocks.gapOf(state));
        }
        return null;
    }

    private @Nullable String throttle(final int firmId, final long gapNanos) {
        long now = clock.getAsLong();
        long last = lastAdmitted.get(firmId);
        if (last != NEVER && now - last < gapNanos) {
            blocks.refused(BreachAction.THROTTLE);
            return throttledText(firmId);
        }
        pendingFirm = firmId;
        pendingAt = now;
        return null;
    }

    /// The request last checked passed every check: under a throttle, its time is the firm's last.
    public void admitted() {
        if (pendingFirm != 0) {
            undoFirm = pendingFirm;
            undoLast = lastAdmitted.put(pendingFirm, pendingAt);
            pendingFirm = 0;
        }
    }

    /// T-0587 review: the request admitted last could not be dispatched (the shard's queue was full),
    /// and is refused as not processed: the firm's last time is put back as it was before it. Once;
    /// a later call, or one after the next check, does nothing.
    public void notDispatched() {
        if (undoFirm != 0) {
            if (undoLast == NEVER) {
                lastAdmitted.remove(undoFirm);
            } else {
                lastAdmitted.put(undoFirm, undoLast);
            }
            undoFirm = 0;
        }
    }

    /// Whether a request of a firm that may be refused for being new is refused by its level
    /// (`reject-new` or stronger): an RFQ party's check (Feature 011 Rule RK-2).
    ///
    /// @param firmId the firm, 0 for none
    /// @return `null` when it may, else the refusal's text
    public @Nullable String refusesNew(final int firmId) {
        if (firmId == 0) {
            return null;
        }
        BreachAction action = blocks.view().firmAction(firmId);
        if (!action.refusesNew()) {
            return null;
        }
        blocks.refused(action);
        return action == BreachAction.HALT ? haltedText(firmId) : refusedText(firmId);
    }

    /// The refusal of a new order or a replace under `reject-new` or `cancel-all`.
    ///
    /// @param firmId the firm
    /// @return the text
    public static String refusedText(final int firmId) {
        return TEXT_PREFIX + firmId + ": new orders refused";
    }

    /// The refusal of any request under `halt`.
    ///
    /// @param firmId the firm
    /// @return the text
    public static String haltedText(final int firmId) {
        return TEXT_PREFIX + firmId + " halted";
    }

    /// The refusal of a request under `throttle`.
    ///
    /// @param firmId the firm
    /// @return the text
    public static String throttledText(final int firmId) {
        return TEXT_PREFIX + firmId + " throttled";
    }
}
