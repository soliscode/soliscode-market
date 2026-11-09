package com.soliscode.market.marketdata;

import java.util.Objects;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.PollIdle;
import com.soliscode.market.api.TradingState;

/// Single-threaded MD event pump (ADR-033 / T-0143) — the
/// [MatchingEventBroker]'s **sole driver** in primary roles.
///
/// Replaces the post-T-0111 `BookChangeConsumer`. Each loop iteration:
///
///   1. drains [MdEventChannel] envelopes in emission order and fans each
///      event to the broker (`DepthCacheUpdater` first, per the broker's
///      registration-order contract);
///   2. returns book buffers to their matching-layer pools via the
///      injected releasers (ownership came across with the envelope —
///      this is the only thread that touches a buffer after enqueue);
///   3. drains the optional [RfqTradePrintChannel] (T-0307, ADR 049 §5)
///      into [MatchingEventBroker#onRfqTrade], so RFQ prints share the
///      broker's single driver;
///   4. runs the optional auxiliary hook — wired by `market-app` to the
///      FIX initial-snapshot drain (`MdFixAcceptorBridge
///      .drainPendingInitialSnapshots`, lease-gated) so the snapshot
///      drain and the fan-out share one thread and the
///      `MdFixEventDispatcher` single-driver invariant holds.
///
/// Idle behaviour follows [PollIdle] (busy-spin in production, parked
/// with progressive backoff in test JVMs); [#wake()] unparks the pump so
/// subscribe-driven snapshot requests are served at thread-wakeup latency.
///
/// Thread safety: single-threaded; owned by the `md-event-pump` thread.
public final class MdEventPump {

    private static final Logger LOG = LoggerFactory.getLogger(MdEventPump.class);

    private final MdEventChannel channel;
    private final MatchingEventBroker broker;
    private final Consumer<Object> bookChangedReleaser;
    private final Consumer<Object> bookDeltaReleaser;

    private final RfqTradePrintChannel.Handler rfqTradeHandler;

    private volatile @Nullable RfqTradePrintChannel rfqTradePrints;
    private volatile @Nullable Runnable auxiliary;
    private volatile @Nullable Thread pumpThread;
    private volatile boolean running = true;

    /// Creates the pump.
    ///
    /// @param channelArg             the event channel to drain
    /// @param brokerArg              the broker to drive
    /// @param bookChangedReleaserArg returns `BookChanged` buffers to their pool
    /// @param bookDeltaReleaserArg   returns `BookDelta` buffers to their pool
    public MdEventPump(final MdEventChannel channelArg,
                       final MatchingEventBroker brokerArg,
                       final Consumer<Object> bookChangedReleaserArg,
                       final Consumer<Object> bookDeltaReleaserArg) {
        this.channel = Objects.requireNonNull(channelArg, "channel");
        this.broker = Objects.requireNonNull(brokerArg, "broker");
        this.bookChangedReleaser = Objects.requireNonNull(bookChangedReleaserArg, "bookChangedReleaser");
        this.bookDeltaReleaser = Objects.requireNonNull(bookDeltaReleaserArg, "bookDeltaReleaser");
        this.rfqTradeHandler = brokerArg::onRfqTrade;
    }

    /// Sets the RFQ trade-print channel the pump drains each iteration after
    /// its event channel (T-0307). Wiring time only; `null` (the default)
    /// means no RFQ prints, as in a process where the RFQ engine does not run.
    ///
    /// @param channelArg the RFQ engine's print channel, or null
    public void setRfqTradePrints(final @Nullable RfqTradePrintChannel channelArg) {
        this.rfqTradePrints = channelArg;
    }

    /// Sets the per-iteration auxiliary hook (e.g. the lease-gated FIX
    /// initial-snapshot drain). May be set or replaced at wiring time;
    /// `null` clears it.
    ///
    /// @param auxiliaryArg the hook, or null
    public void setAuxiliary(final @Nullable Runnable auxiliaryArg) {
        this.auxiliary = auxiliaryArg;
    }

    /// Unparks the pump thread (no-op before [#run()] starts). Wired as
    /// the bridge's pending-snapshot wakeup so subscribes are served at
    /// thread-wakeup latency even while the channel is quiet.
    public void wake() {
        final Thread t = pumpThread;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    /// Processes all currently-queued events plus one auxiliary pass.
    /// Exposed for unit tests; production uses [#run()].
    ///
    /// @return the number of envelopes processed
    public int processEvents() {
        int processed = 0;
        MdEvent event;
        while ((event = channel.poll()) != null) {
            try {
                dispatch(event);
            } catch (final RuntimeException e) {
                // The broker already exception-isolates per listener; this
                // guard keeps an unexpected broker/release failure from
                // killing the pump thread.
                LOG.warn("MD event pump dispatch failed", e);
            } finally {
                releaseBuffer(event);
                channel.release(event);
            }
            processed++;
        }
        final RfqTradePrintChannel rfq = rfqTradePrints;
        if (rfq != null) {
            processed += drainRfqTradePrints(rfq);
        }
        final Runnable aux = auxiliary;
        if (aux != null) {
            try {
                aux.run();
            } catch (final RuntimeException e) {
                LOG.warn("MD event pump auxiliary hook failed", e);
            }
        }
        return processed;
    }

    /// Main loop. Blocks until [#stop()] is called.
    public void run() {
        pumpThread = Thread.currentThread();
        final PollIdle.Idler idler = PollIdle.newIdler();
        while (running) {
            int work = processEvents();
            idler.idle(work);
        }
    }

    /// Signals the loop to stop and wakes the thread so shutdown is prompt.
    public void stop() {
        running = false;
        wake();
    }

    private int drainRfqTradePrints(final RfqTradePrintChannel rfq) {
        int drained = 0;
        while (true) {
            try {
                drained += rfq.drain(rfqTradeHandler);
                return drained;
            } catch (final RuntimeException e) {
                // The broker isolates listeners; a failure here loses that one
                // print, and the loop resumes with the next.
                drained++;
                LOG.warn("MD event pump RFQ trade-print dispatch failed", e);
            }
        }
    }

    private void dispatch(final MdEvent event) {
        switch (event.type()) {
            case MdEvent.TYPE_BOOK_CHANGED -> {
                final Object ref = event.ref();
                if (ref != null) {
                    broker.onBookChanged(event.instrumentId(), (BookChanged) ref);
                }
            }
            case MdEvent.TYPE_BOOK_DELTA -> {
                final Object ref = event.ref();
                if (ref != null) {
                    broker.onBookDelta(event.instrumentId(), (BookDelta) ref);
                }
            }
            case MdEvent.TYPE_TRADE -> broker.onTrade(event.instrumentId(),
                    event.v1(), event.v2(), event.v3(), event.flag(), event.v4());
            case MdEvent.TYPE_SECURITY_STATE -> {
                final TradingState state = event.state();
                if (state != null) {
                    broker.onSecurityState(event.instrumentId(), state,
                            event.i1(), event.v2());
                }
            }
            case MdEvent.TYPE_SYSTEM_EVENT ->
                    broker.onSystemEvent(event.i1(), event.v2());
            default -> LOG.warn("Unknown MD event type {}", event.type());
        }
    }

    private void releaseBuffer(final MdEvent event) {
        final Object ref = event.ref();
        if (ref == null) {
            return;
        }
        if (event.type() == MdEvent.TYPE_BOOK_CHANGED) {
            bookChangedReleaser.accept(ref);
        } else if (event.type() == MdEvent.TYPE_BOOK_DELTA) {
            bookDeltaReleaser.accept(ref);
        }
    }
}
