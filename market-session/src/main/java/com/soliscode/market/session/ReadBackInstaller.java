/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.TimeInForce;

/// T-0513 (ADR 056, section 4, step 4) — builds a gateway's state from what an aggregation replica
/// answers at the gateway's start or takeover: a context for each open order, from its client
/// block; the `ClOrdID` index, with the used ones; each session's open exposure and resting-order
/// counts, from what was counted for each order; and the good-till-date orders, for the expiry
/// monitor.
///
/// Nothing here is recorded anywhere: the state is a copy of what the shards' logs hold. No request
/// is pending on an order that is read back (every request of the gateway before is before the
/// fence, and so is answered in the state), and every session is logged off.
///
/// Thread safety: one thread, before the gateway's acceptor is bound and before the outbound
/// poller is given an event.
public final class ReadBackInstaller {

    private static final Logger LOG = LoggerFactory.getLogger(ReadBackInstaller.class);

    private final OrderContextStore store;
    private final @Nullable OpenOrderTrackers exposure;
    private final @Nullable RestingOrderCounts resting;
    private final IntFunction<@Nullable String> symbolOf;
    private @Nullable FirmOpenOrderTracker firmExposure;
    private final List<MutableOrderContext> goodTillDate = new ArrayList<>();
    private int orders;
    private int suspended;
    private int used;
    private int clashes;
    private int highestSession;

    /// Creates the installer.
    ///
    /// @param storeArg the gateway's order contexts
    /// @param exposureArg the sessions' open exposure, or `null` where it is not tracked
    /// @param restingArg the resting-order counts, or `null` where they are not kept
    /// @param symbolOfArg an instrument's FIX symbol by its id, or `null` for one that is not known
    public ReadBackInstaller(final OrderContextStore storeArg, final @Nullable OpenOrderTrackers exposureArg,
            final @Nullable RestingOrderCounts restingArg, final IntFunction<@Nullable String> symbolOfArg) {
        this.store = storeArg;
        this.exposure = exposureArg;
        this.resting = restingArg;
        this.symbolOf = symbolOfArg;
    }

    /// T-0584 (ADR 058, section 4): the firms' open-exposure tracker that the read-back seeds from
    /// each order's `firmCounted`. Set before the first [#order].
    ///
    /// @param tracker the tracker, or `null` where it is not kept
    public void firmExposure(final @Nullable FirmOpenOrderTracker tracker) {
        this.firmExposure = tracker;
    }

    /// One open order of the answer.
    ///
    /// @param block the order's client block: the order as it is after its last accepted replace
    /// @param isSuspended whether the order is suspended (it never reached the matching engine)
    /// @param openQuantity its open quantity
    /// @param doneQuantity its filled quantity
    /// @param fillValue the sum of its fills' price times quantity
    /// @param clOrdId its `ClOrdID` now
    /// @param previousClOrdId the one it had before its last accepted replace or cancel, or empty
    /// @throws IllegalStateException if the order's instrument is not known to this gateway
    public void order(final ClientBlock.Order block, final boolean isSuspended, final long openQuantity,
            final long doneQuantity, final long fillValue, final String clOrdId, final String previousClOrdId) {
        OrderContext terms = block.order();
        String symbol = symbolOf.apply(terms.instrumentId());
        if (symbol == null) {
            // Never a quiet loss: a gateway that cannot build an open order does not serve.
            throw new IllegalStateException("read-back: open order " + terms.orderId() + " is of instrument "
                    + terms.instrumentId() + ", which this gateway does not know");
        }
        MutableOrderContext ctx = contextOf(block, symbol, openQuantity, doneQuantity, fillValue, clOrdId,
                previousClOrdId);
        if (isSuspended) {
            ctx.markSuspended();
            ctx.markSuspendedEntrySent(); // its entry is in the log: a sweep's end may follow it
            suspended++;
        }
        noteClash(clOrdId, terms.orderId());
        store.put(ctx);
        if (!isSuspended) {
            count(terms, block.counted());
        } else if (resting != null) {
            // T-0584: a suspended order is counted as the live path counts it: in its session, and in its
            // firm (restingCounted) when it has one.
            resting.install(terms.orderId(), terms.sessionId(), block.restingCounted() ? terms.firmId() : 0);
        }
        if (firmExposure != null) {
            // T-0584 (ADR 058, section 4): the firm's count, suspended orders included, as the live path
            firmExposure.installOrder(terms.firmId(), terms.orderId(), block.firmCounted());
        }
        // T-0522 (ADR 057, section 2): the local number of the session (the read-back holds only this
        // gateway's producer's orders).
        highestSession = Math.max(highestSession, SessionIds.local(terms.sessionId()));
        if (terms.timeInForce() == TimeInForce.GTD.wireValue()) {
            goodTillDate.add(ctx);
        }
        orders++;
    }

    /// Two records under one key, from a gateway that held two texts apart which are equal in
    /// their blocks: both are built, and the index names the later one.
    private void noteClash(final String clOrdId, final long orderId) {
        Long holder = store.lookupByClOrdId(clOrdId);
        if (holder != null && holder != orderId) {
            clashes++;
            LOG.error("Read-back: orders {} and {} have the same ClOrdID in their blocks ({})", holder, orderId,
                    clOrdId);
        }
    }

    /// Counts an order that reached the matching engine against its session, as when it was accepted.
    private void count(final OrderContext terms, final long counted) {
        int session = terms.sessionId(); // T-0522: the order's own session, not its id's top bits
        if (exposure != null && counted > 0) {
            exposure.installOrder(session, terms.orderId(), counted);
        }
        if (resting != null) {
            resting.install(terms.orderId(), session, terms.firmId());
        }
    }

    /// An order as a replica's record has it: its terms from its client block, its quantities, the
    /// value of its fills and its two `ClOrdID`s. The context is not stored: [#order] stores the
    /// gateway's own, and a report that is sent again is made from one ([WaitingReports.Report]).
    ///
    /// @param block the order's client block
    /// @param symbol the instrument's FIX symbol
    /// @param openQuantity its open quantity
    /// @param doneQuantity its filled quantity
    /// @param fillValue the sum of its fills' price times quantity
    /// @param clOrdId its `ClOrdID`
    /// @param previousClOrdId the one before its last accepted replace or cancel, or empty
    /// @return the context
    public static MutableOrderContext contextOf(final ClientBlock.Order block, final String symbol,
            final long openQuantity, final long doneQuantity, final long fillValue, final String clOrdId,
            final String previousClOrdId) {
        MutableOrderContext ctx = new MutableOrderContext(block.order(), symbol, block.account(),
                block.senderCompId());
        ctx.restoreClOrdIds(clOrdId, previousClOrdId.isEmpty() ? null : previousClOrdId);
        ctx.restoreFillState(doneQuantity, fillValue < 0 ? -1L : 0L, fillValue, openQuantity, (char) 0, 0L);
        return ctx;
    }

    /// One used `ClOrdID` of the answer. The current `ClOrdID` of an open order is in the index
    /// already; any other is kept for the retention.
    ///
    /// @param clOrdId the `ClOrdID`
    /// @param orderId the order that used it
    /// @param nowMillis the time
    public void usedClOrdId(final String clOrdId, final long orderId, final long nowMillis) {
        MutableOrderContext open = store.get(orderId);
        if (open != null && clOrdId.equals(open.clOrdId())) {
            return;
        }
        store.installUsedClOrdId(clOrdId, orderId, nowMillis);
        used++;
    }

    /// The open good-till-date orders that were built, for the expiry monitor
    /// ([GtdExpiryMonitor#recover]).
    ///
    /// @return the orders' contexts
    public List<MutableOrderContext> goodTillDate() {
        return List.copyOf(goodTillDate);
    }

    /// The highest session number in the order ids that were built: a session that logs on is
    /// given a number above it, so that no new session shares one with an order read back.
    ///
    /// @return the session number, 0 with no order
    public int highestSession() {
        return highestSession;
    }

    /// {@return the open orders built}
    public int orders() {
        return orders;
    }

    /// {@return how many of them are suspended}
    public int suspended() {
        return suspended;
    }

    /// {@return the used `ClOrdID`s kept beside the open orders' current ones}
    public int usedClOrdIds() {
        return used;
    }

    /// {@return the pairs of orders whose `ClOrdID`s are equal in their blocks}
    public int clashes() {
        return clashes;
    }
}
