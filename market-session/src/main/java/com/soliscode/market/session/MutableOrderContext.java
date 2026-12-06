/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.WideSum;

/// Mutable session-layer context for a live order. Wraps the immutable `OrderContext` from
/// `market-api` and adds mutable fill-tracking fields managed by
/// `ExecutionReportBuilder`.
///
/// **Threading (T-0151).** Instances are published via
/// `OrderContextStore`'s `ConcurrentHashMap` (safe publication of all
/// constructor state) and then mutated from TWO thread families: the
/// inbound FixLibrary-poller thread (`updateClOrdId`, `updateExecInst`,
/// `updatePegParams`, `setPendingReplace`, `markSuspended` — via
/// `ArtioFixTranslator`) and the outbound event-processing threads
/// (`addFill`, `reverseFill`, `setPendingReplace`, `setCancelText` — via
/// `ArtioExecutionReportBuilder`). Every post-publication-mutable field is
/// therefore either `volatile` (blind-write flags and override fields) or
/// guarded by this object's monitor (the fill-state trio
/// `cumQty`/`cumNotional`/`leavesQty`, whose updates are compound
/// read-modify-writes — `addFill`/`reverseFill` and their readers are
/// `synchronized`, giving both atomicity and visibility). `pendingReplace`
/// is written by both families but only as blind flag set/clear —
/// last-write-wins is the intended semantics.
///
/// Immutable fields (orderId, clOrdId, instrumentId, sessionId, side, etc.) are stored in the
/// wrapped `OrderContext`. Mutable state (cumQty, cumNotional, leavesQty, pendingReplace) is
/// held directly.
///
/// Thread safety: session thread (T1) only — no synchronization.
public final class MutableOrderContext {

    /// T-0587 review — no one has claimed this suspended order's end ([#claimSuspendedEnd]).
    public static final int END_UNCLAIMED = 0;
    /// T-0587 review — the client's cancel claimed this suspended order's end.
    public static final int END_BY_CLIENT = 1;
    /// T-0587 review — the venue (the block sweep, for a breach level) claimed this suspended order's end.
    public static final int END_BY_VENUE = 2;

    /// [#closedStatus()] value: the order was cancelled.
    public static final char CLOSED_CANCELLED = '4';
    /// [#closedStatus()] value: the order expired.
    public static final char CLOSED_EXPIRED = 'C';
    /// [#closedStatus()] value: the order was rejected when it was entered.
    public static final char CLOSED_REJECTED = '8';

    private static final AtomicIntegerFieldUpdater<MutableOrderContext> SUSPENDED_END_CLAIM =
            AtomicIntegerFieldUpdater.newUpdater(MutableOrderContext.class, "suspendedEndClaim");

    private final OrderContext immutable;
    /// T-0286 — the order's current terms: the order as entered, or as its latest replace the
    /// matching engine confirmed. Read for the order type, time in force, price, quantities,
    /// expiry and stop price; everything else comes from [#immutable] and the overrides below.
    private volatile OrderContext terms;

    // Mutable fill tracking
    private long cumQty;
    // T-0290: the cumulative quantity × price as a signed 128-bit sum ([WideSum]); at the price
    // scale of 10⁹ it outgrows a long (ADR 046).
    private long cumNotionalHi;
    private long cumNotionalLo;
    private long leavesQty;
    // T-0389: the journal position the fill state recorded in the context log is as of; the
    // start-up rebuild applies only this order's events after it. 0 if none is recorded.
    private long fillStateAsOf;
    private volatile boolean pendingReplace;
    // resolved from InstrumentService at order-entry time
    private String symbol;
    // FIX Account string (tag 1), may be null
    private @Nullable String account;
    /// Stable participant identity (FIX SenderCompID at the time of
    /// order entry) for ownership lookups (T-0025 / Feature 035 T1-5).
    /// Used by [OrderContextStore#findByCompIdAndClOrdId] so cancels /
    /// replaces resolve to the correct context even after the
    /// participant's session has been re-established with a different
    /// `sessionId`.
    private volatile @Nullable String senderCompID;

    // Mutable peg param overrides — populated on cancel/replace (Feature 025)
    private volatile boolean pegParamsOverridden;
    private volatile byte overridePegType;
    private volatile int overridePegOffset;
    private volatile long overridePegLimitPrice;

    // Mutable ExecInst override — populated on cancel/replace under
    // policy `ALLOW_CHANGE` (T-0043).
    private volatile boolean execInstOverridden;
    private volatile int overrideExecInst;

    /// T-0046 — Session-originated cancel text (FIX tag 58) to stamp on
    /// the outbound `ExecutionReport ExecType=4 (Cancelled)` when the
    /// matching layer's ack arrives. Set by `CinbBestPriceMonitor` (and
    /// reusable by future session-side cancel paths such as T-0045
    /// suspended cancel). Cleared by `ExecutionReportBuilder` after
    /// stamping. `null` means no custom text; the ER will not carry tag 58.
    /// Also doubles as an idempotency marker: the monitor skips orders
    /// whose `cancelText` is already set so a duplicate
    /// `BestPriceCache.update` cannot dispatch a second Cancel.
    private volatile @Nullable String cancelText;

    /// T-0045 — Suspended-order state machine flag. Set by
    /// `FIXTranslator.translateNewOrder` when the inbound `35=D` carries
    /// `ExecInst='S'`; cleared only when the order is cancelled (the
    /// only v1 exit from the suspended state — there is no admin
    /// "release" path). Suspended orders live in `OrderContextStore`
    /// but never reach the matching engine; outbound ER lifecycle is
    /// driven entirely by the session layer
    /// (`ExecutionReportBuilder.buildSuspended` /
    /// `buildSuspendedCancel`).
    private volatile boolean suspended;
    /// T-0587 review — `true` once a suspended order's entry is in its shard's dispatch (or the order
    /// came from a read-back, whose entry is in the log): only then may the sweep send its end, which
    /// must follow the entry. Written by the order-entry thread before it checks the firm's breach
    /// state; the poller's scan of suspended orders reads it after it publishes that state
    /// ([BlockSweep#onSuspendedSent]).
    private volatile boolean suspendedEntrySent;
    /// T-0587 review — who is ending this suspended order: [#END_UNCLAIMED], [#END_BY_CLIENT] or
    /// [#END_BY_VENUE]. The client's cancel (order-entry thread) and the block sweep (the poller's or the
    /// decider's thread) each take it by compare-and-set before they dispatch the order's end, so that
    /// one end only is sent; a dispatch that fails gives it back.
    private volatile int suspendedEndClaim;

    private volatile @Nullable String currentClOrdId;
    // saved before each replace so EXEC_REPLACE can emit OrigClOrdID (tag 41)
    private volatile @Nullable String prevClOrdId;
    /// T-0214 — `true` once a participant's `OrderCancelRequest` for this order has been
    /// accepted and forwarded: the cancel confirmation then answers that request.
    private volatile boolean cancelRequested;
    /// T-0214 — how the order ended without being filled, once the venue has reported it:
    /// `'4'` cancelled, `'C'` expired, or 0 while it has not. A fill is read from the
    /// quantities instead. The context stays in the store after the order ends, so this is
    /// what tells a later request that the order is no longer open.
    private volatile char closedStatus;
    /// T-0219 — the participant's cancel or cancel/replace request that has been forwarded
    /// and not yet resolved, with what is needed to undo it if it is refused; `null` if none.
    private volatile @Nullable PendingRequest pendingRequest;
    /// T-0274 — the `ClOrdID` of this order's latest refused request, still known to the store
    /// as this order's (a cancel of it is answered from the order); `null` if none.
    private volatile @Nullable String refusedClOrdId;
    /// T-0271: the order has closed and its context is on its way out of the store.
    private volatile boolean retiring;

    /// Creates a mutable context wrapping the given immutable order
    /// context. Equivalent to calling the senderCompID-aware
    /// constructor with `null` for `senderCompID` — preserved for
    /// callers that don't yet propagate the participant identity.
    ///
    /// @param immutableArg the immutable order context from market-api
    /// @param symbolArg the resolved FIX Symbol
    /// @param accountArg the FIX Account string (tag 1), may be `null`
    public MutableOrderContext(final OrderContext immutableArg, final String symbolArg,
                               final @Nullable String accountArg) {
        this(immutableArg, symbolArg, accountArg, null);
    }

    /// Creates a mutable context wrapping the given immutable order
    /// context and recording the participant's FIX `SenderCompID`
    /// (T-0025 / Feature 035 T1-5).
    ///
    /// @param immutableArg the immutable order context from market-api
    /// @param symbolArg the resolved FIX Symbol
    /// @param accountArg the FIX Account string (tag 1), may be `null`
    /// @param senderCompIDArg the participant's FIX SenderCompID at the
    ///        time of order entry, may be `null` for legacy callers
    public MutableOrderContext(final OrderContext immutableArg, final String symbolArg,
                               final @Nullable String accountArg, final @Nullable String senderCompIDArg) {
        this.immutable = immutableArg;
        this.terms = immutableArg;
        this.leavesQty = immutableArg.quantity();
        this.cumQty = 0;
        this.cumNotionalHi = 0;
        this.cumNotionalLo = 0;
        this.pendingReplace = false;
        this.symbol = symbolArg;
        this.account = accountArg;
        this.senderCompID = senderCompIDArg;
    }

    // --- Accessors for immutable fields ---

    /// Returns the server-assigned order identifier.
    /// @return the order identifier
    public long orderId()       { return immutable.orderId(); }

    /// Returns the current client order identifier (may be updated on cancel/replace).
    /// @return the client order identifier
    public String clOrdId()     {
        return currentClOrdId != null ? currentClOrdId : immutable.clOrdId();
    }
    /// Updates the client order identifier on cancel/replace, saving the pre-replace
    /// value so `ExecutionReportBuilder` can emit `OrigClOrdID` (tag 41).
    /// @param newClOrdId the replacement client order identifier
    public void updateClOrdId(final @Nullable String newClOrdId) {
        this.prevClOrdId = currentClOrdId != null ? currentClOrdId : immutable.clOrdId();
        this.currentClOrdId = newClOrdId;
    }
    /// T-0513 (ADR 056, section 4): gives an order that a gateway reads back the `ClOrdID` it has
    /// now and the one it had before its last accepted replace or cancel request.
    /// @param current the order's `ClOrdID` now
    /// @param previous the one before it, or `null` if it never changed
    void restoreClOrdIds(final String current, final @Nullable String previous) {
        this.currentClOrdId = current;
        this.prevClOrdId = previous;
    }
    /// Returns the ClOrdID that was active immediately before the most recent replace, or
    /// {@code null} if no replace has occurred.
    /// @return the previous client order identifier
    public @Nullable String prevClOrdId() { return prevClOrdId; }
    /// Returns the instrument identifier.
    /// @return the instrument identifier
    public int instrumentId()   { return immutable.instrumentId(); }
    /// Returns the session identifier.
    /// @return the session identifier
    public int sessionId()      { return immutable.sessionId(); }
    /// Returns the order side (0=Buy, 1=Sell).
    /// @return the side
    public int side()           { return immutable.side(); }
    /// Returns the domain order type.
    /// @return the order type
    public int orderType()      { return terms.orderType(); }
    /// Returns the FIX TimeInForce value.
    /// @return the time-in-force
    public int timeInForce()    { return terms.timeInForce(); }
    /// Returns the parsed `ExecInst` flag set (FIX tag 18) as a bitmask.
    /// See [com.soliscode.market.api.features.ExecInstFlags] for bit
    /// positions. If [#updateExecInst] has overridden the immutable
    /// value (cancel/replace under `ALLOW_CHANGE`), the override is
    /// returned.
    /// @return the ExecInst bitmask
    public int execInst() {
        return execInstOverridden ? overrideExecInst : immutable.execInst();
    }

    /// Replaces the resting order's parsed `ExecInst` mask. Used by
    /// `FIXTranslator.translateCancelReplace` under
    /// `ExecInstCancelReplacePolicy.ALLOW_CHANGE` (T-0043) so subsequent
    /// session-side gates and ER echoes see the new mask.
    /// @param newMask the new bitmask
    public void updateExecInst(final int newMask) {
        this.execInstOverridden = true;
        this.overrideExecInst = newMask;
    }
    /// Returns the limit price (fixed-point x 10,000), as last confirmed (T-0286).
    /// @return the price
    public long price()         { return terms.price(); }
    /// Returns the order quantity (`OrderQty`): as entered, or as the latest confirmed replace
    /// set it (T-0286).
    /// @return the quantity
    public long quantity()      { return terms.quantity(); }
    /// Returns the iceberg display quantity, as last confirmed (T-0286).
    /// @return the display quantity
    public long displayQuantity() { return terms.displayQuantity(); }
    /// Returns the minimum fill quantity, as last confirmed (T-0286).
    /// @return the minimum quantity
    public long minQuantity()   { return terms.minQuantity(); }
    /// Returns the account identifier.
    /// @return the account identifier
    public int accountId()      { return immutable.accountId(); }
    /// Returns the firm identifier.
    /// @return the firm identifier
    public int firmId()         { return immutable.firmId(); }
    /// Returns the GTD expiry time in epoch milliseconds.
    /// @return the GTD expiry time
    public long gtdExpireAt()   { return terms.gtdExpireAt(); }
    /// Returns the receipt timestamp in nanoseconds.
    /// @return the receipt timestamp
    public long receiptTimestampNs() { return immutable.receiptTimestampNs(); }
    /// Returns the raw FIX ExpireDate string (tag 432, YYYYMMDD), or {@code null} if not GTD.
    /// @return the expire date string
    public @Nullable String expireDate() { return terms.expireDate(); }
    /// Returns the stop trigger price (fixed-point x 10,000); 0 if not a stop order.
    /// @return the stop price
    public long stopPx() { return terms.stopPx(); }
    /// Returns the peg type wire value (Feature 025); 0=NONE.
    /// May be overridden by a subsequent cancel/replace.
    /// @return the peg type
    public byte pegType()         { return pegParamsOverridden ? overridePegType       : immutable.pegType(); }
    /// Returns the signed tick offset for pegging (Feature 025); 0 if absent.
    /// May be overridden by a subsequent cancel/replace.
    /// @return the peg offset
    public int pegOffset()        { return pegParamsOverridden ? overridePegOffset      : immutable.pegOffset(); }
    /// Returns the peg price cap fixed-point x 10,000 (Feature 025); 0 if absent.
    /// May be overridden by a subsequent cancel/replace.
    /// @return the peg limit price
    public long pegLimitPrice()   { return pegParamsOverridden ? overridePegLimitPrice  : immutable.pegLimitPrice(); }

    /// Updates the peg parameters on a cancel/replace so execution report echo reflects
    /// the new params.  Only called when at least one FIX peg tag (1094/211/1096) was
    /// present in the OrderCancelReplaceRequest.
    ///
    /// @param pegType       new peg type wire value
    /// @param pegOffset     new signed tick offset
    /// @param pegLimitPrice new price cap (fixed-point x 10,000; 0 = no cap)
    public void updatePegParams(final byte pegType, final int pegOffset, final long pegLimitPrice) {
        this.overridePegType       = pegType;
        this.overridePegOffset     = pegOffset;
        this.overridePegLimitPrice = pegLimitPrice;
        this.pegParamsOverridden   = true;
    }

    // --- Accessors for enriched session fields ---

    /// Returns the resolved FIX Symbol.
    /// @return the symbol
    public String symbol()  { return symbol; }
    /// Returns the FIX Account string (tag 1), or `null`.
    /// @return the account string
    public @Nullable String account() { return account; }
    /// Returns the participant's FIX `SenderCompID` at the time of
    /// order entry (T-0025 / Feature 035 T1-5), or `null` if the
    /// context was created via a legacy constructor that did not
    /// propagate it.
    /// @return the SenderCompID
    public @Nullable String senderCompID() { return senderCompID; }
    /// Updates the recorded FIX `SenderCompID`. Used by recovery /
    /// replay paths that populate the participant identity after
    /// initial construction.
    /// @param senderCompIDArg the participant's FIX SenderCompID
    public void setSenderCompID(final @Nullable String senderCompIDArg) {
        this.senderCompID = senderCompIDArg;
    }

    // --- Mutable fill-tracking accessors ---

    /// Returns the cumulative filled quantity.
    /// @return the cumulative quantity
    public synchronized long cumQty()      { return cumQty; }
    /// Returns the average fill price: the cumulative quantity × price over the cumulative
    /// quantity, rounded half up to the price scale (ADR 046, Feature 002); 0 before any fill.
    /// @return the average price ([com.soliscode.market.api.PriceScale])
    public synchronized long averagePrice() {
        if (cumQty <= 0 || WideSum.isNegative(cumNotionalHi)) {
            return 0L;
        }
        return WideSum.divideRoundHalfUp(cumNotionalHi, cumNotionalLo, cumQty);
    }
    /// Returns the remaining (leaves) quantity.
    /// @return the leaves quantity
    public synchronized long leavesQty()   { return leavesQty; }
    /// T-0389 — Returns the high half of the cumulative quantity × price ([WideSum]).
    /// @return the high 64 bits
    public synchronized long cumNotionalHi() { return cumNotionalHi; }
    /// T-0389 — Returns the low half of the cumulative quantity × price ([WideSum]).
    /// @return the low 64 bits
    public synchronized long cumNotionalLo() { return cumNotionalLo; }
    /// T-0389 — Returns the journal position the order's recorded fill state is as of.
    /// @return the position, or 0 if no fill state is recorded
    public synchronized long fillStateAsOf() { return fillStateAsOf; }

    /// T-0389 — Records that the order's fill state, as it is now, is recorded as of a journal
    /// position: the start-up rebuild then applies only the order's events after it.
    /// @param position the journal position
    public synchronized void fillStateRecorded(final long position) {
        this.fillStateAsOf = position;
    }

    /// T-0389 — Takes the fill state the context log recorded: the quantities, the closed status
    /// and the journal position they are as of.
    /// @param cum the cumulative quantity
    /// @param notionalHi the cumulative quantity × price, high 64 bits
    /// @param notionalLo the cumulative quantity × price, low 64 bits
    /// @param leaves the leaves quantity
    /// @param closed the closed status, or 0
    /// @param asOf the journal position the state is as of
    public synchronized void restoreFillState(final long cum, final long notionalHi, final long notionalLo,
                                              final long leaves, final char closed, final long asOf) {
        this.cumQty = cum;
        this.cumNotionalHi = notionalHi;
        this.cumNotionalLo = notionalLo;
        this.leavesQty = leaves;
        this.closedStatus = closed;
        this.fillStateAsOf = asOf;
    }

    /// Returns `true` if a cancel/replace is pending for this order.
    /// @return the pending-replace flag
    public boolean isPendingReplace() { return pendingReplace; }

    /// Sets the pending-replace flag.
    /// @param pendingReplaceArg `true` if a cancel/replace is pending
    public void setPendingReplace(final boolean pendingReplaceArg) {
        this.pendingReplace = pendingReplaceArg;
    }

    /// T-0046 — Returns the cancel reason text to stamp on the next
    /// `ExecutionReport ExecType=4` for this order, or `null` if none.
    /// @return the pending cancel text, or `null`
    public @Nullable String cancelText() { return cancelText; }

    /// Sets (or clears) the cancel reason text. Set by session-side
    /// cancel paths (CINB monitor; future suspended-cancel) before
    /// dispatching the matching-layer Cancel; cleared by
    /// `ExecutionReportBuilder` once stamped on the outbound 35=8.
    /// @param text the text to attach, or `null` to clear
    public void setCancelText(final @Nullable String text) { this.cancelText = text; }

    /// T-0214 — Returns how the order ended without being filled: [#CLOSED_CANCELLED],
    /// [#CLOSED_EXPIRED], or 0 if the venue has not reported either.
    /// @return the closed status, or 0
    public char closedStatus() { return closedStatus; }

    /// T-0214 — Records that the venue reported the order cancelled or expired. Called on the
    /// outbound event path when that report is built.
    /// @param closedStatusArg [#CLOSED_CANCELLED] or [#CLOSED_EXPIRED]
    public void setClosedStatus(final char closedStatusArg) {
        this.closedStatus = closedStatusArg;
    }

    /// T-0219 — What a forwarded cancel or cancel/replace request changed on this context, so
    /// a refusal (by the matching engine, or because the request could not be queued) can put
    /// everything back: the order's `ClOrdID` chain, its peg and `ExecInst` overrides, and the
    /// exposure the request's pre-trade check added.
    ///
    /// @param cancelReplace `true` for a cancel/replace request, `false` for a cancel request
    /// @param requestClOrdId the request's `ClOrdID` (the order's id while the request is pending)
    /// @param priorClOrdId the order's `ClOrdID` before the request
    /// @param priorPrevClOrdId the order's previous `ClOrdID` before the request, or `null`
    /// @param priorPegOverridden whether peg parameters were overridden before the request
    /// @param priorPegType the peg type override before the request
    /// @param priorPegOffset the peg offset override before the request
    /// @param priorPegLimitPrice the peg limit override before the request
    /// @param priorExecInstOverridden whether `ExecInst` was overridden before the request
    /// @param priorExecInst the `ExecInst` override before the request
    /// @param sessionExposureChanged whether accepting the request changed what the session's
    ///        exposure tracker holds for the order (T-0221)
    /// @param priorSessionNotional what the session tracker held for the order before, or -1
    /// @param firmExposureChanged whether accepting the request changed what the firm's
    ///        exposure tracker holds for the order
    /// @param priorFirmNotional what the firm tracker held for the order before, or -1
    /// @param replacement T-0286: a cancel/replace request's terms, which the order takes when
    ///        the matching engine confirms the replace; `null` for a cancel request
    public record PendingRequest(
            boolean cancelReplace, String requestClOrdId, String priorClOrdId,
            @Nullable String priorPrevClOrdId,
            boolean priorPegOverridden, byte priorPegType, int priorPegOffset, long priorPegLimitPrice,
            boolean priorExecInstOverridden, int priorExecInst,
            boolean sessionExposureChanged, long priorSessionNotional,
            boolean firmExposureChanged, long priorFirmNotional,
            @Nullable OrderContext replacement) { }

    /// T-0219 — Returns the forwarded, unresolved cancel or cancel/replace request, or `null`.
    /// @return the pending request, or `null`
    public @Nullable PendingRequest pendingRequest() { return pendingRequest; }

    /// T-0387 — The order's last accepted `ClOrdID`: the id it had before a pending cancel or
    /// cancel/replace renamed it, or its current id when none is pending. Reports other than the
    /// request's own confirmation carry it (FIX 4.4 Volume 4, Appendix D).
    /// @return the last accepted `ClOrdID`
    public String lastAcceptedClOrdId() {
        PendingRequest pending = pendingRequest;
        return pending != null ? pending.priorClOrdId() : clOrdId();
    }

    /// T-0387 — The `ClOrdID (11)` a report of a matching event for this order carries: its last
    /// accepted id ([#lastAcceptedClOrdId()]) while a cancel or cancel/replace is pending, whatever
    /// the event (the order's acknowledgement, T-0378, its rejection on entry, T-0219, a fill, an
    /// unsolicited cancel or expiry), except for two that follow the request and carry its id:
    ///
    ///   - its confirmation: a replace for a cancel/replace, a cancel for a cancel (the pairing
    ///     the report builder resolves the request by; on the live route it has cleared the
    ///     request by now, and on a following spare it has not);
    ///   - the fills a replace makes against the book, which matching reports before the replace's
    ///     confirmation and marks ([MatchingEvent#isReplaceFill()]).
    /// @param event the matching event being reported
    /// @return the `ClOrdID` to report
    public String reportedClOrdId(final MatchingEvent event) {
        PendingRequest pending = pendingRequest;
        if (pending == null) {
            return clOrdId();
        }
        int execType = event.execType();
        boolean confirms = pending.cancelReplace()
                ? execType == ExecType.REPLACE.wireValue()
                : execType == ExecType.CANCELLED.wireValue();
        boolean replaceFill = pending.cancelReplace() && event.isReplaceFill();
        return confirms || replaceFill ? clOrdId() : pending.priorClOrdId();
    }

    /// T-0219 — Records a cancel or cancel/replace request about to be forwarded, capturing
    /// the state it is about to change. Call **before** renaming the order or applying the
    /// request's peg / `ExecInst` changes (and record it, T-0378, after applying them).
    /// @param cancelReplace `true` for a cancel/replace request
    /// @param requestClOrdId the request's `ClOrdID`
    /// @param sessionExposureChanged whether the request changed the order's session exposure
    /// @param priorSessionNotional what the session tracker held for the order before, or -1
    /// @param firmExposureChanged whether the request changed the order's firm exposure
    /// @param priorFirmNotional what the firm tracker held for the order before, or -1
    /// @param replacement T-0286: a cancel/replace request's terms, or `null` for a cancel
    public void beginRequest(final boolean cancelReplace, final String requestClOrdId,
                             final boolean sessionExposureChanged, final long priorSessionNotional,
                             final boolean firmExposureChanged, final long priorFirmNotional,
                             final @Nullable OrderContext replacement) {
        this.pendingRequest = new PendingRequest(cancelReplace, requestClOrdId, clOrdId(), prevClOrdId,
                pegParamsOverridden, overridePegType, overridePegOffset, overridePegLimitPrice,
                execInstOverridden, overrideExecInst,
                sessionExposureChanged, priorSessionNotional, firmExposureChanged, priorFirmNotional,
                replacement);
    }

    /// Records a request without replacement terms (as [#beginRequest(boolean, String, boolean, long,
    /// boolean, long, OrderContext)] with `null`).
    /// @param cancelReplace `true` for a cancel/replace request
    /// @param requestClOrdId the request's `ClOrdID`
    /// @param sessionExposureChanged whether the request changed the order's session exposure
    /// @param priorSessionNotional what the session tracker held for the order before, or -1
    /// @param firmExposureChanged whether the request changed the order's firm exposure
    /// @param priorFirmNotional what the firm tracker held for the order before, or -1
    public void beginRequest(final boolean cancelReplace, final String requestClOrdId,
                             final boolean sessionExposureChanged, final long priorSessionNotional,
                             final boolean firmExposureChanged, final long priorFirmNotional) {
        beginRequest(cancelReplace, requestClOrdId, sessionExposureChanged, priorSessionNotional,
                firmExposureChanged, priorFirmNotional, null);
    }

    /// Records a request that changes no exposure and no terms (a cancel).
    /// @param cancelReplace `true` for a cancel/replace request
    /// @param requestClOrdId the request's `ClOrdID`
    public void beginRequest(final boolean cancelReplace, final String requestClOrdId) {
        beginRequest(cancelReplace, requestClOrdId, false, -1L, false, -1L, null);
    }

    /// T-0286 — The order takes a confirmed replace's terms (its order type, time in force,
    /// price, quantities, expiry and stop price). Its fill state is unchanged.
    /// @param replacement the terms the replace request carried
    public void applyTerms(final OrderContext replacement) {
        this.terms = replacement;
    }

    /// T-0286 — The order's terms, as last confirmed: what the context log and the session
    /// journal record for a replace.
    /// @return the terms
    public OrderContext terms() {
        return terms;
    }

    /// T-0286 — Sets the leaves quantity a confirmed replace reports.
    /// @param leaves the replace event's leaves quantity
    public synchronized void replaced(final long leaves) {
        this.leavesQty = Math.max(0, leaves);
    }

    /// T-0286 — Sets the leaves quantity from the terms and the fills, `OrderQty` less `CumQty`:
    /// for terms recovered from the context log or the session journal, without their event.
    public synchronized void restateLeaves() {
        this.leavesQty = Math.max(0, terms.quantity() - cumQty);
    }

    /// T-0219 — Forgets the pending request once it is resolved (applied, or undone).
    public void clearPendingRequest() { this.pendingRequest = null; }

    /// T-0378 — The pending request as the context log and the session journal record it, or
    /// `null` if none is pending. Call once the request has been applied (its peg and `ExecInst`
    /// changes made). What a refusal puts back is recorded as the values the order had (overridden
    /// or as entered), and a replace's terms carry the peg and `ExecInst` values the request gave
    /// the order, so a recovered request puts back and applies the same values whatever the
    /// recovering context was built from (its entry, or a spare's snapshot of it).
    /// @return the request to record, or `null`
    public @Nullable PendingRequest recordedRequest() {
        PendingRequest r = pendingRequest;
        if (r == null) {
            return null;
        }
        OrderContext t = r.replacement();
        OrderContext applied = t == null ? null : new OrderContext(t.orderId(), t.clOrdId(), t.instrumentId(),
                t.sessionId(), t.side(), t.orderType(), t.timeInForce(), t.price(), t.quantity(),
                t.displayQuantity(), t.minQuantity(), t.accountId(), t.firmId(), t.gtdExpireAt(),
                t.receiptTimestampNs(), t.expireDate(), t.stopPx(), pegType(), pegOffset(), pegLimitPrice(),
                execInst());
        boolean peg = r.priorPegOverridden();
        boolean inst = r.priorExecInstOverridden();
        return new PendingRequest(r.cancelReplace(), r.requestClOrdId(), r.priorClOrdId(), r.priorPrevClOrdId(),
                true, peg ? r.priorPegType() : immutable.pegType(), peg ? r.priorPegOffset() : immutable.pegOffset(),
                peg ? r.priorPegLimitPrice() : immutable.pegLimitPrice(),
                true, inst ? r.priorExecInst() : immutable.execInst(),
                r.sessionExposureChanged(), r.priorSessionNotional(), r.firmExposureChanged(), r.priorFirmNotional(),
                applied);
    }

    /// T-0378 — Gives the order a request recovered from the context log or the session journal
    /// (a restart, a spare), as recorded by [#recordedRequest()]: the request, the flags its
    /// acceptance set (`pendingReplace` for a cancel/replace, `cancelRequested` for a cancel), and
    /// the order's peg and `ExecInst` values: those a replace gives it, or a cancel's (the order's
    /// as it was, which also puts back an earlier refused request whose end was recorded after
    /// this one began). An order already renamed to the request (a spare's
    /// snapshot records the context after the rename) takes the link to its `ClOrdID` before it,
    /// which the rename would have set.
    /// @param request the recovered request
    public void restoreRequest(final PendingRequest request) {
        this.pendingRequest = request;
        this.pendingReplace = request.cancelReplace();
        this.cancelRequested = !request.cancelReplace();
        OrderContext applied = request.replacement();
        if (request.cancelReplace() && applied != null) {
            updatePegParams(applied.pegType(), applied.pegOffset(), applied.pegLimitPrice());
            updateExecInst(applied.execInst());
        } else if (!request.cancelReplace()) {
            if (request.priorPegOverridden()) {
                updatePegParams(request.priorPegType(), request.priorPegOffset(), request.priorPegLimitPrice());
            }
            if (request.priorExecInstOverridden()) {
                updateExecInst(request.priorExecInst());
            }
        }
        if (request.requestClOrdId().equals(clOrdId()) && !request.requestClOrdId().equals(request.priorClOrdId())) {
            this.prevClOrdId = request.priorClOrdId();
        }
    }

    /// T-0378 — Ends a recovered request when its end is read from the context log or the
    /// session journal: only if it is the request pending, named by its `ClOrdID`, so an end
    /// written just after the next request was accepted does not end that one. A refused request's
    /// peg and `ExecInst` values and previous-`ClOrdID` link are put back, as [#restoreAfterRefusal]
    /// does (its `ClOrdID` is put back by its own record).
    /// @param requestClOrdId the ended request's `ClOrdID`
    /// @param refused whether the request was refused (rather than answered, or never forwarded)
    /// @return `true` if the pending request was that one and is ended
    public boolean endRequest(final String requestClOrdId, final boolean refused) {
        PendingRequest pending = pendingRequest;
        if (pending == null || !pending.requestClOrdId().equals(requestClOrdId)) {
            return false;
        }
        if (refused) {
            restoreAfterRefusal(pending);
            return true;
        }
        this.pendingRequest = null;
        this.pendingReplace = false;
        this.cancelRequested = false;
        return true;
    }

    /// T-0274 — The `ClOrdID` of this order's latest refused request, which the store keeps as
    /// this order's until the order's `ClOrdID` retention ends.
    /// @return the `ClOrdID`, or `null` if no request of this order has been refused
    public @Nullable String refusedClOrdId() { return refusedClOrdId; }

    /// T-0274 — Records the `ClOrdID` of a refused request (see [#refusedClOrdId()]).
    /// @param clOrdId the refused request's `ClOrdID`
    /// @return the one it replaces, or `null`
    @Nullable String refused(final String clOrdId) {
        String earlier = refusedClOrdId;
        this.refusedClOrdId = clOrdId;
        return earlier;
    }

    /// T-0219 — Puts back the peg and `ExecInst` overrides and the previous-`ClOrdID` link a
    /// refused request changed, and clears its flags. The `ClOrdID` itself is restored through
    /// `OrderContextStore`, which owns the lookup index.
    /// @param request the refused request
    void restoreAfterRefusal(final PendingRequest request) {
        this.pegParamsOverridden = request.priorPegOverridden();
        this.overridePegType = request.priorPegType();
        this.overridePegOffset = request.priorPegOffset();
        this.overridePegLimitPrice = request.priorPegLimitPrice();
        this.execInstOverridden = request.priorExecInstOverridden();
        this.overrideExecInst = request.priorExecInst();
        this.prevClOrdId = request.priorPrevClOrdId();
        this.pendingReplace = false;
        this.cancelRequested = false;
        this.pendingRequest = null;
    }

    /// T-0214 — Returns `true` if a participant's cancel request for this order has been
    /// accepted, so the next cancel confirmation answers it (and carries `OrigClOrdID`). An
    /// unsolicited cancel (expiry, self-match prevention, cancel-on-disconnect, mass cancel,
    /// admin) leaves this `false`.
    /// @return whether an accepted cancel request is outstanding
    public boolean isCancelRequested() { return cancelRequested; }

    /// T-0214 — Records (or withdraws, when the request could not be forwarded) an accepted
    /// participant cancel request. Set on the inbound thread before the cancel is dispatched.
    /// @param cancelRequestedArg `true` when a cancel request has been accepted
    public void setCancelRequested(final boolean cancelRequestedArg) {
        this.cancelRequested = cancelRequestedArg;
    }

    /// T-0045 — Returns `true` if this order is parked in the
    /// session-side suspended state (never forwarded to matching).
    /// @return `true` when the order was placed with `ExecInst='S'`
    public boolean isSuspended() { return suspended; }

    /// T-0045 — Marks this order as suspended. One-way transition:
    /// the only v1 exit from suspended is a participant cancel that
    /// removes the context from `OrderContextStore` entirely.
    public void markSuspended() { this.suspended = true; }

    /// T-0587 review — whether this suspended order's entry has been dispatched to its shard (or read
    /// back from the log), so that its end can follow it.
    /// @return `true` once [#markSuspendedEntrySent] was called
    public boolean isSuspendedEntrySent() { return suspendedEntrySent; }

    /// T-0587 review — marks this suspended order's entry as dispatched to its shard (or read back).
    public void markSuspendedEntrySent() { this.suspendedEntrySent = true; }

    /// T-0587 review — claims this suspended order's end for one party, if no one has claimed it. The
    /// party that takes the claim sends the end; any other sends nothing.
    /// @param by [#END_BY_CLIENT] or [#END_BY_VENUE]
    /// @return `true` if this call took the claim
    public boolean claimSuspendedEnd(final int by) {
        return SUSPENDED_END_CLAIM.compareAndSet(this, END_UNCLAIMED, by);
    }

    /// T-0587 review — gives back a claim on this suspended order's end whose dispatch failed, so that
    /// a retry (the sweep's, or the client's next cancel) can take it.
    /// @param by the party that holds the claim
    public void releaseSuspendedEnd(final int by) {
        SUSPENDED_END_CLAIM.compareAndSet(this, by, END_UNCLAIMED);
    }

    /// T-0587 review — who has claimed this suspended order's end.
    /// @return [#END_UNCLAIMED], [#END_BY_CLIENT] or [#END_BY_VENUE]
    public int suspendedEndClaim() { return suspendedEndClaim; }

    /// Records a fill: increments cumQty and cumNotional, decrements leavesQty.
    ///
    /// @param fillQty quantity filled
    /// @param fillPrice the fill price ([com.soliscode.market.api.PriceScale])
    public synchronized void addFill(final long fillQty, final long fillPrice) {
        cumQty += fillQty;
        long pHi = WideSum.productHi(fillQty, fillPrice);
        long pLo = WideSum.productLo(fillQty, fillPrice);
        cumNotionalHi = WideSum.addHi(cumNotionalHi, cumNotionalLo, pHi, pLo);
        cumNotionalLo = WideSum.addLo(cumNotionalLo, pLo);
        leavesQty = Math.max(0, leavesQty - fillQty);
    }

    /// Reverses a fill: decrements cumQty and cumNotional, increments leavesQty.
    /// Used by `ExecutionReportBuilder` when processing `BUST_CANCEL` events.
    ///
    /// @param fillQty quantity to reverse
    /// @param fillPrice the fill price ([com.soliscode.market.api.PriceScale])
    public synchronized void reverseFill(final long fillQty, final long fillPrice) {
        cumQty = Math.max(0, cumQty - fillQty);
        long pLo = WideSum.productLo(fillQty, fillPrice);
        long nHi = WideSum.negateHi(WideSum.productHi(fillQty, fillPrice), pLo);
        long nLo = WideSum.negateLo(pLo);
        long hi = WideSum.addHi(cumNotionalHi, cumNotionalLo, nHi, nLo);
        long lo = WideSum.addLo(cumNotionalLo, nLo);
        boolean below = WideSum.isNegative(hi);
        cumNotionalHi = below ? 0L : hi;
        cumNotionalLo = below ? 0L : lo;
        leavesQty = Math.min(terms.quantity(), leavesQty + fillQty);
    }

    /// Returns the wrapped immutable `OrderContext`: the order as entered. Its current terms,
    /// after a replace, are [#terms()].
    ///
    /// @return the immutable order context
    public OrderContext toImmutable() {
        return immutable;
    }

    /// T-0271: marks the context as that of a closed order, once.
    ///
    /// @return `true` the first time, `false` after
    synchronized boolean markRetiring() {
        if (retiring) {
            return false;
        }
        retiring = true;
        return true;
    }
}
