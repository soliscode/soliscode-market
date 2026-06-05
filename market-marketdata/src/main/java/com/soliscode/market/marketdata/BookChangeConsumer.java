package com.soliscode.market.marketdata;

import java.util.function.Consumer;
import java.util.function.Supplier;

import org.jctools.queues.SpscArrayQueue;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.PollIdle;

/// Single-threaded buffer-recycling pump (T-0111).
///
/// **Background.** Pre-T-0111, the consumer drove the `MatchingEventBroker`.
/// That conflicted with T-0111's design where the matching-dispatch thread
/// invokes the broker synchronously via `InstrumentProcessor`'s
/// `matchingEventListener` slot. With two threads driving a
/// single-threaded broker, the fan-out invariant breaks. T-0111 resolves
/// this by making the matching thread the broker's sole driver in
/// primaries; the consumer is reduced to its buffer-recycling +
/// observability role.
///
/// **Responsibilities (post-T-0111).**
///
///   - Drains pooled `BookChangedBuffer` / `MutableBookDelta` instances
///     from the matching-layer SPSC queues and returns them to their
///     pools via the configured releaser. Listeners have already read
///     the event values on the matching thread before the buffer landed
///     in the queue.
///   - Offers a `MarketDataPoint` record to the optional observability
///     sink queue.
///   - Periodically reports applied position to the optional standby
///     lag monitor.
///
/// Thread safety: single-threaded — owned by the market-data consumer
/// thread.
public class BookChangeConsumer {

    private final DepthCacheStore depthCacheStore;

    private final Supplier<BookChanged> bookChangedSource;
    private final Consumer<Object> bufferReleaser;

    /// Optional `BookDelta` source.
    private final @Nullable Supplier<BookDelta> bookDeltaSource;

    /// Buffer releaser for `BookDelta` events. Paired with `bookDeltaSource`.
    private final @Nullable Consumer<BookDelta> bookDeltaReleaser;

    /// Optional SPSC queue to the time-series sink (null if disabled).
    private final @Nullable SpscArrayQueue<MarketDataPoint> sinkQueue;

    /// Optional standby lag monitor (null in primary roles).
    private final @Nullable MarketDataStandbyLagMonitor lagMonitor;

    private volatile boolean running = true;
    private long lastAppliedPosition = -1L;
    private long lagCheckIntervalNs = 1_000_000_000L; // 1 second
    private long lastLagCheckNs = 0L;

    /// Creates a consumer without a `BookDelta` drain.
    public BookChangeConsumer(
            final DepthCacheStore depthCacheStoreArg,
            final Supplier<BookChanged> bookChangedSourceArg,
            final Consumer<Object> bufferReleaserArg,
            final @Nullable SpscArrayQueue<MarketDataPoint> sinkQueueArg,
            final @Nullable MarketDataStandbyLagMonitor lagMonitorArg) {
        this(depthCacheStoreArg, bookChangedSourceArg, bufferReleaserArg,
                /*bookDeltaSourceArg=*/null, /*bookDeltaReleaserArg=*/null,
                sinkQueueArg, lagMonitorArg);
    }

    /// Creates a consumer that drains both `BookChanged` and `BookDelta`.
    public BookChangeConsumer(
            final DepthCacheStore depthCacheStoreArg,
            final Supplier<BookChanged> bookChangedSourceArg,
            final Consumer<Object> bufferReleaserArg,
            final @Nullable Supplier<BookDelta> bookDeltaSourceArg,
            final @Nullable Consumer<BookDelta> bookDeltaReleaserArg,
            final @Nullable SpscArrayQueue<MarketDataPoint> sinkQueueArg,
            final @Nullable MarketDataStandbyLagMonitor lagMonitorArg) {
        this.depthCacheStore = depthCacheStoreArg;
        this.bookChangedSource = bookChangedSourceArg;
        this.bufferReleaser = bufferReleaserArg;
        this.bookDeltaSource = bookDeltaSourceArg;
        this.bookDeltaReleaser = bookDeltaReleaserArg;
        this.sinkQueue = sinkQueueArg;
        this.lagMonitor = lagMonitorArg;
    }

    /// Main event loop. Called repeatedly by the owning thread.
    public int processEvents() {
        int processed = drainBookChangedEvents();
        processed += drainBookDeltaEvents();

        if (lagMonitor != null) {
            long now = System.nanoTime();
            if (now - lastLagCheckNs >= lagCheckIntervalNs) {
                lagMonitor.checkLag(lastAppliedPosition);
                lastLagCheckNs = now;
            }
        }

        return processed;
    }

    /// Main loop. Blocks until `stop()` is called.
    public void run() {
        final PollIdle.Idler idler = PollIdle.newIdler();
        while (running) {
            int work = processEvents();
            idler.idle(work);
        }
    }

    /// Signals the event loop to stop.
    public void stop() {
        running = false;
    }

    /// Returns the last applied event log position. Used by the lag monitor.
    public long lastAppliedPosition() {
        return lastAppliedPosition;
    }

    private int drainBookChangedEvents() {
        int count = 0;
        BookChanged event;
        while ((event = bookChangedSource.get()) != null) {
            offerToSink(event.instrumentId());
            bufferReleaser.accept(event);
            lastAppliedPosition++;
            count++;
        }
        return count;
    }

    private int drainBookDeltaEvents() {
        Supplier<BookDelta> source = bookDeltaSource;
        if (source == null) {
            return 0;
        }
        int count = 0;
        BookDelta delta;
        while ((delta = source.get()) != null) {
            Consumer<BookDelta> releaser = bookDeltaReleaser;
            if (releaser != null) {
                releaser.accept(delta);
            }
            lastAppliedPosition++;
            count++;
        }
        return count;
    }

    private void offerToSink(final int instrumentId) {
        if (sinkQueue == null) {
            return;
        }
        DepthCacheEntry entry = depthCacheStore.get(instrumentId);
        if (entry == null) {
            return;
        }
        MarketDataPoint point = new MarketDataPoint(
            instrumentId,
            System.nanoTime(),
            entry.bidCount(),
            entry.askCount(),
            copyArray(entry, true, true),
            copyArray(entry, true, false),
            copyArray(entry, false, true),
            copyArray(entry, false, false),
            entry.lastPx(),
            entry.lastQty(),
            entry.tradingStatus(),
            entry.highPx(),
            entry.lowPx(),
            entry.openPx(),
            entry.closePx(),
            entry.totalVolume()
        );
        sinkQueue.offer(point);
    }

    private long[] copyArray(final DepthCacheEntry entry, final boolean bid, final boolean price) {
        int count = bid ? entry.bidCount() : entry.askCount();
        long[] arr = new long[count];
        for (int i = 0; i < count; i++) {
            if (bid) {
                arr[i] = price ? entry.bidPrice(i) : entry.bidQty(i);
            } else {
                arr[i] = price ? entry.askPrice(i) : entry.askQty(i);
            }
        }
        return arr;
    }
}
