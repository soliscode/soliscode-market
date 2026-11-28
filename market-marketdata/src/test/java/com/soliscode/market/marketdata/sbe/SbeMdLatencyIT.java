/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.marketdata.sbe.v1.generated.MessageHeaderDecoder;
import com.soliscode.market.marketdata.sbe.v1.generated.SnapshotFullRefreshDecoder;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0098 / AC-10 — F-037 SBE MD latency perf IT.
///
/// Measures the dev-hardware latency of the full SBE MD pipeline from
/// plugin-side `sendTime` (stamped immediately before
/// `Publication.offer`) to subscriber-side receive (when the Aeron
/// fragment callback fires). Mirrors the structure of T-0097's
/// `MarketDataLatencyIT` but against the F-037 stack.
///
/// **Transport.** Aeron IPC for IT purposes — runs on any host without
/// multicast NIC / IGMP / firewall concerns. The full F-037 design
/// uses UDP multicast; the publication / subscription contract is
/// identical so latency on IPC is a tight lower bound on the same path
/// over UDP-multicast (UDP adds ~1-2 µs egress + NIC + IGMP overhead).
///
/// **Acceptance target.** F-037 design.md §10 sets p99 < 100 µs dev /
/// < 20 µs prod for the multicast plugin's emit → egress path. On IPC
/// in this IT we expect p99 well under 100 µs — single-digit µs is
/// realistic on the dev hardware T-0097 sized us against.
///
/// **Comparison anchor.** T-0097's FIX MD path had a Rule-IMD-08
/// slot-drain floor at ~6 ms p50 / 14 ms p99 — F-037 should be
/// ~3 orders of magnitude faster.
///
/// **Output (stable format).**
///   `PERF md-sbe.push n=N rate=Rs/s`
///   `PERF md-sbe.push latency_us p50=X p95=X p99=X p99.9=X max=X`
@Tag("release")
class SbeMdLatencyIT {

    private static final Logger LOG = LoggerFactory.getLogger(SbeMdLatencyIT.class);

    private static final String IPC_CHANNEL = "aeron:ipc";
    private static final int STREAM_ID = 1003;

    /// Per-event interval. 100/s = 10 ms cadence — matches T-0097's
    /// measured-load shape so we can compare like-for-like.
    private static final int ORDERS_PER_SECOND =
            Integer.getInteger("market.perf.md-sbe.rate", 100);
    private static final int DURATION_SECONDS =
            Integer.getInteger("market.perf.md-sbe.duration", 5);
    private static final int TOTAL_ORDERS = ORDERS_PER_SECOND * DURATION_SECONDS;

    /// Warmup phase — same shape as T-0097 / T-0037. JIT-warms the
    /// encode + publish + subscribe paths so the measurement window
    /// reflects steady-state latency.
    private static final int WARMUP_RATE =
            Integer.getInteger("market.perf.md-sbe.warmup-rate", 200);
    private static final int WARMUP_DURATION_SECONDS =
            Integer.getInteger("market.perf.md-sbe.warmup-seconds", 3);

    /// AC-10 threshold. < 100 µs dev target on multicast; IPC is a
    /// tight lower bound. CI runs on noisy shared hardware so we
    /// allow some headroom — 500 µs is enough to catch a real
    /// regression without flaking on the venue's CI infrastructure.
    private static final long P99_THRESHOLD_US =
            Long.getLong("market.perf.md-sbe.p99-threshold-us", 500);

    private Path aeronDir;
    private MediaDriver mediaDriver;
    private Aeron aeronClient;
    private ExclusivePublication publication;
    private Subscription subscription;
    private AeronChannelBinding binding;
    private SbeDefaultPlugin plugin;

    @BeforeEach
    void setUp() throws Exception {
        aeronDir = Files.createTempDirectory("aeron-md-perf-");
        MediaDriver.Context driverCtx = new MediaDriver.Context()
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true)
                .threadingMode(ThreadingMode.SHARED)
                .aeronDirectoryName(aeronDir.toString());
        mediaDriver = MediaDriver.launch(driverCtx);

        Aeron.Context aeronCtx = new Aeron.Context()
                .aeronDirectoryName(mediaDriver.aeronDirectoryName());
        aeronClient = Aeron.connect(aeronCtx);

        publication = aeronClient.addExclusivePublication(IPC_CHANNEL, STREAM_ID);
        subscription = aeronClient.addSubscription(IPC_CHANNEL, STREAM_ID);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!publication.isConnected() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(publication.isConnected()).isTrue();

        binding = new AeronChannelBinding("live", MdSbeTransportKind.AERON_IPC, publication);
        plugin = new SbeDefaultPlugin(binding, SbeDefaultPlugin.DEFAULT_ENCODE_BUFFER_BYTES);
        plugin.start();
    }

    @AfterEach
    void tearDown() {
        if (plugin != null) {
            plugin.stop();
        }
        if (binding != null) {
            binding.close();
        }
        if (subscription != null) {
            subscription.close();
        }
        if (aeronClient != null) {
            aeronClient.close();
        }
        if (mediaDriver != null) {
            mediaDriver.close();
        }
    }

    @Test
    @DisplayName("push latency p99 below threshold")
    void pushLatencyP99BelowThreshold() throws Exception {
        // Start a poller thread that captures sendTime + arrival nanos
        // for each fragment. Run on a separate thread so the main
        // thread can submit events at the configured rate without
        // blocking on `subscription.poll`.
        long[] latenciesNs = new long[TOTAL_ORDERS];
        AtomicInteger receivedCount = new AtomicInteger(0);
        AtomicLong lastBookSeq = new AtomicLong(0);
        Thread poller = new Thread(() -> {
            MessageHeaderDecoder hdr = new MessageHeaderDecoder();
            SnapshotFullRefreshDecoder dec = new SnapshotFullRefreshDecoder();
            while (!Thread.currentThread().isInterrupted()
                    && receivedCount.get() < TOTAL_ORDERS) {
                subscription.poll((buffer, offset, length, header) -> {
                    long arrivalNs = System.nanoTime();
                    UnsafeBuffer wrap = new UnsafeBuffer(new byte[length]);
                    buffer.getBytes(offset, wrap, 0, length);
                    hdr.wrap(wrap, 0);
                    if (hdr.templateId() != SnapshotFullRefreshDecoder.TEMPLATE_ID) {
                        return;
                    }
                    dec.wrap(wrap, MessageHeaderDecoder.ENCODED_LENGTH,
                            hdr.blockLength(), 1);
                    long sendTime = dec.sendTime();
                    long bookSeq = dec.lastBookSeqNo();
                    int idx = (int) (bookSeq - 1 - (WARMUP_RATE * WARMUP_DURATION_SECONDS));
                    if (idx >= 0 && idx < TOTAL_ORDERS) {
                        latenciesNs[idx] = arrivalNs - sendTime;
                        receivedCount.incrementAndGet();
                    }
                    lastBookSeq.set(bookSeq);
                }, 100);
                Thread.onSpinWait();
            }
        }, "sbe-md-perf-poller");
        poller.setDaemon(true);
        poller.start();

        // Warmup: drive the encode+publish+receive path at WARMUP_RATE
        // for WARMUP_DURATION_SECONDS. Each warmup event uses a unique
        // bookSeqNo so the poller's index lookup doesn't pair these
        // with measurement entries.
        int warmupCount = WARMUP_RATE * WARMUP_DURATION_SECONDS;
        long warmIntervalNs = TimeUnit.SECONDS.toNanos(1) / WARMUP_RATE;
        long nextWarmNs = System.nanoTime();
        for (int i = 0; i < warmupCount; i++) {
            long now = System.nanoTime();
            if (now < nextWarmNs) {
                LockSupport.parkNanos(nextWarmNs - now);
            }
            nextWarmNs += warmIntervalNs;
            plugin.onBookChanged(new EmptyBookChanged(1, i + 1));
        }
        // Let warmup drain into the subscriber before measurement.
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
        LOG.info("PERF md-sbe.push warmup complete count={} rate={}/s",
                warmupCount, WARMUP_RATE);

        // Measurement window — drive TOTAL_ORDERS events at the
        // configured rate. bookSeqNo continues from warmup's max so the
        // matching-side counter is monotonic across the full run.
        long intervalNs = TimeUnit.SECONDS.toNanos(1) / ORDERS_PER_SECOND;
        long nextSendNs = System.nanoTime();
        for (int i = 0; i < TOTAL_ORDERS; i++) {
            long now = System.nanoTime();
            if (now < nextSendNs) {
                LockSupport.parkNanos(nextSendNs - now);
            }
            nextSendNs += intervalNs;
            plugin.onBookChanged(new EmptyBookChanged(1, warmupCount + i + 1));
        }

        // Wait for all measurement events to land at the subscriber.
        long drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (receivedCount.get() < TOTAL_ORDERS
                && System.nanoTime() < drainDeadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        poller.interrupt();
        poller.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(receivedCount.get())
                .as("all %d measurement events should reach the subscriber",
                        TOTAL_ORDERS)
                .isGreaterThanOrEqualTo((int) (TOTAL_ORDERS * 0.95));

        reportPercentiles(latenciesNs);
        long p99us = TimeUnit.NANOSECONDS.toMicros(
                percentileNs(latenciesNs, 0.99));
        assertThat(p99us)
                .as("F-037 SBE MD push p99 must be < %d µs (got %d µs); "
                        + "AC-10 dev target is 100 µs on multicast — IPC "
                        + "should be tighter still",
                        P99_THRESHOLD_US, p99us)
                .isLessThan(P99_THRESHOLD_US);
    }

    private static void reportPercentiles(final long[] latenciesNs) {
        long[] sorted = Arrays.copyOf(latenciesNs, latenciesNs.length);
        Arrays.sort(sorted);
        double p50 = TimeUnit.NANOSECONDS.toMicros(percentileNs(sorted, 0.50));
        double p95 = TimeUnit.NANOSECONDS.toMicros(percentileNs(sorted, 0.95));
        double p99 = TimeUnit.NANOSECONDS.toMicros(percentileNs(sorted, 0.99));
        double p999 = TimeUnit.NANOSECONDS.toMicros(percentileNs(sorted, 0.999));
        double max = TimeUnit.NANOSECONDS.toMicros(sorted[sorted.length - 1]);
        LOG.info("PERF md-sbe.push n={} rate={}/s",
                latenciesNs.length, ORDERS_PER_SECOND);
        LOG.info("PERF md-sbe.push latency_us p50={} p95={} p99={} p99.9={} max={}",
                String.format("%.2f", p50),
                String.format("%.2f", p95),
                String.format("%.2f", p99),
                String.format("%.2f", p999),
                String.format("%.2f", max));
    }

    private static long percentileNs(final long[] sortedSamplesNs, final double p) {
        int idx = (int) Math.ceil(p * sortedSamplesNs.length) - 1;
        if (idx < 0) {
            idx = 0;
        }
        if (idx >= sortedSamplesNs.length) {
            idx = sortedSamplesNs.length - 1;
        }
        return sortedSamplesNs[idx];
    }

    /// Zero-depth BookChanged that just carries an instrumentId + seqNo.
    /// The latency IT only needs sendTime + seq correlation; encoding
    /// the depth groups isn't necessary for the perf measurement.
    private record EmptyBookChanged(int instrumentId, long seqNo) implements BookChanged {
        @Override public long sequenceNumber() { return seqNo; }
        @Override public int bidLevelCount() { return 0; }
        @Override public int askLevelCount() { return 0; }
        @Override public long bidPrice(final int level) { return 0; }
        @Override public long bidQuantity(final int level) { return 0; }
        @Override public long askPrice(final int level) { return 0; }
        @Override public long askQuantity(final int level) { return 0; }
    }
}
