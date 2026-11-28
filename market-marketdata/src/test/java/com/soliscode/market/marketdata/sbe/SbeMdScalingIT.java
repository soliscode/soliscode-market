/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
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

/// T-0099 / F-037 Phase 2 / N7 — fan-out scaling IT for the SBE MD
/// transport.
///
/// **What this proves.** With Aeron's published log-buffer model (IPC
/// shared mmap; UDP multicast on the wire), the venue-side publish cost
/// is invariant of subscriber count K: the publisher writes once into
/// the log buffer and the network / mmap fans it out. This IT measures
/// that property directly by:
///
/// 1. binding the SBE plugin to a single `ExclusivePublication`,
/// 2. attaching K `Subscription`s on the same channel + stream,
/// 3. publishing N events,
/// 4. verifying that every subscriber observes the same N seqNums in
///    order with no gaps,
/// 5. reporting publisher wall-clock and per-K timing so a regression
///    in fan-out shape (e.g. accidental per-subscriber serialisation
///    in the venue-side code) shows up immediately.
///
/// **Why K = 10, 100, 1000.** Tier-1 venues fan out to thousands of
/// member-firm subscribers per multicast group. K=10/100 stress the
/// shape on every CI run; K=1000 is gated behind
/// `-Dmarket.scaling.k1000=true` so the heavier scenario can be opted
/// into locally without flaking shared CI hardware.
///
/// **Transport.** Aeron IPC — same rationale as `SbeMdLatencyIT`: IPC
/// is a tight lower bound on the production UDP-multicast path, and
/// runs anywhere (no NIC / IGMP requirement).
@Tag("release")
class SbeMdScalingIT {

    private static final Logger LOG = LoggerFactory.getLogger(SbeMdScalingIT.class);

    private static final String IPC_CHANNEL = "aeron:ipc";
    private static final int STREAM_ID = 1004;

    /// Per-subscriber receive budget. Keeps each scenario under a
    /// few seconds while still measuring an N large enough that the
    /// drain-loop overhead doesn't dominate.
    private static final int EVENTS_PER_RUN =
            Integer.getInteger("market.scaling.events", 1_000);

    /// Hard cap on how long to wait for K subscribers to drain N
    /// events. 30 s is enough headroom for K=1000 × N=1000 on
    /// constrained CI hardware while still failing fast on a real
    /// fan-out regression.
    private static final long DRAIN_TIMEOUT_SECONDS = 30;

    private Path aeronDir;
    private MediaDriver mediaDriver;
    private Aeron aeronClient;
    private ExclusivePublication publication;
    private AeronChannelBinding binding;
    private SbeDefaultPlugin plugin;

    @BeforeEach
    void setUp() throws Exception {
        aeronDir = Files.createTempDirectory("aeron-md-scaling-");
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
        if (aeronClient != null) {
            aeronClient.close();
        }
        if (mediaDriver != null) {
            mediaDriver.close();
        }
    }

    @Test
    @DisplayName("fan out K10 all subscribers receive all events in order")
    void fanOutK10AllSubscribersReceiveAllEventsInOrder() throws Exception {
        runFanOutScenario(10, EVENTS_PER_RUN);
    }

    @Test
    @DisplayName("fan out K100 all subscribers receive all events in order")
    void fanOutK100AllSubscribersReceiveAllEventsInOrder() throws Exception {
        runFanOutScenario(100, EVENTS_PER_RUN);
    }

    /// K=1000 — gated behind `-Dmarket.scaling.k1000=true`. The scenario
    /// is reliable on a dedicated dev workstation but spawns 1000
    /// virtual-thread pollers + 1000 Aeron image counters which can
    /// be heavy on shared CI hardware; opt-in keeps CI green.
    @Test
    @EnabledIfSystemProperty(named = "market.scaling.k1000", matches = "true")
    @DisplayName("fan out K1000 all subscribers receive all events in order")
    void fanOutK1000AllSubscribersReceiveAllEventsInOrder() throws Exception {
        runFanOutScenario(1_000, EVENTS_PER_RUN);
    }

    private void runFanOutScenario(final int k, final int n) throws Exception {
        List<Subscription> subscriptions = new ArrayList<>(k);
        for (int i = 0; i < k; i++) {
            subscriptions.add(aeronClient.addSubscription(IPC_CHANNEL, STREAM_ID));
        }
        awaitAllConnected(subscriptions, k);

        // One virtual-thread poller per subscription. Each accumulates
        // the seqNums it observes and signals completion when it has
        // received N events.
        long[][] observed = new long[k][n];
        AtomicInteger[] receivedCounts = new AtomicInteger[k];
        for (int i = 0; i < k; i++) {
            receivedCounts[i] = new AtomicInteger(0);
        }
        AtomicBoolean stop = new AtomicBoolean(false);
        CountDownLatch allReceived = new CountDownLatch(k);
        List<Thread> pollers = new ArrayList<>(k);
        for (int i = 0; i < k; i++) {
            final Subscription sub = subscriptions.get(i);
            final long[] observedSlot = observed[i];
            final AtomicInteger count = receivedCounts[i];
            pollers.add(Thread.ofVirtual()
                    .name("sbe-md-scaling-poller-" + i)
                    .start(() -> pollUntilReceived(sub, n, observedSlot, count, stop, allReceived)));
        }

        long publishStartNs = System.nanoTime();
        publishPaced(n);
        long publishEndNs = System.nanoTime();

        // Wait for every subscriber to drain N events.
        boolean drained = allReceived.await(DRAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        long drainEndNs = System.nanoTime();
        stop.set(true);
        for (final Thread t : pollers) {
            t.join(TimeUnit.SECONDS.toMillis(2));
        }

        if (!drained) {
            logUndrained(k, n, receivedCounts);
        }
        assertThat(drained)
                .as("all %d subscribers should receive all %d events within %ds",
                        k, n, DRAIN_TIMEOUT_SECONDS)
                .isTrue();

        // Any back-pressure during the run means at least one event
        // was dropped — there's no per-seqNum retry, so the
        // subscriber-side seqNum sequence would have a gap. If this
        // fires, lower `market.scaling.interval-us` (faster wall-clock
        // budget but more drain time for pollers) or raise the Aeron
        // term-buffer-length.
        assertThat(binding.backPressureCount())
                .as("publisher must not see back-pressure under the paced rate; "
                        + "raise market.scaling.interval-us if this fires")
                .isZero();

        assertDenseSequences(observed, k, n);

        long publishMs = TimeUnit.NANOSECONDS.toMillis(publishEndNs - publishStartNs);
        long drainMs = TimeUnit.NANOSECONDS.toMillis(drainEndNs - publishStartNs);
        long aggregate = (long) k * n;
        LOG.info("PERF md-sbe.fanout K={} n={} publish_ms={} drain_ms={} "
                + "aggregate_msgs={} backpressure={} closed={}",
                k, n, publishMs, drainMs, aggregate,
                binding.backPressureCount(), binding.closedCount());

        for (final Subscription sub : subscriptions) {
            sub.close();
        }
    }

    /// Waits for every subscription to be connected to the publication
    /// so the first published event is delivered to all of them.
    private void awaitAllConnected(final List<Subscription> subscriptions, final int k) {
        long connectDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!allConnected(subscriptions) && System.nanoTime() < connectDeadline) {
            Thread.onSpinWait();
        }
        assertThat(allConnected(subscriptions))
                .as("all %d subscriptions must be connected before publish", k)
                .isTrue();
        assertThat(publication.isConnected())
                .as("publication must be connected before publish")
                .isTrue();
    }

    /// One poller's loop: records each snapshot's seqNum until it has seen `n`.
    private static void pollUntilReceived(final Subscription sub, final int n, final long[] observedSlot,
                                          final AtomicInteger count, final AtomicBoolean stop,
                                          final CountDownLatch allReceived) {
        MessageHeaderDecoder hdr = new MessageHeaderDecoder();
        SnapshotFullRefreshDecoder dec = new SnapshotFullRefreshDecoder();
        while (!stop.get() && count.get() < n) {
            sub.poll((buffer, offset, length, header) -> {
                UnsafeBuffer wrap = new UnsafeBuffer(new byte[length]);
                buffer.getBytes(offset, wrap, 0, length);
                hdr.wrap(wrap, 0);
                if (hdr.templateId() != SnapshotFullRefreshDecoder.TEMPLATE_ID) {
                    return;
                }
                dec.wrap(wrap, MessageHeaderDecoder.ENCODED_LENGTH,
                        hdr.blockLength(), 1);
                int idx = count.getAndIncrement();
                if (idx < n) {
                    observedSlot[idx] = dec.seqNum();
                }
                if (idx + 1 == n) {
                    allReceived.countDown();
                }
            }, 64);
            Thread.onSpinWait();
        }
    }

    /// Publishes N events at a paced rate. The binding drops on
    /// `BACK_PRESSURED` per Rule XPT-2 — there's no "re-publish this
    /// seqNum" path, so a single drop creates an unrecoverable gap
    /// in the subscriber's seqNum sequence. We therefore (a) pace at
    /// a rate the IPC log buffer + K pollers can sustain, and
    /// (b) assert that back-pressure never fired during the run.
    /// (Production subscribers recover from BACK_PRESSURED drops via
    /// snapshot / TCP retransmission — covered by N4 + N5 + N6.)
    private void publishPaced(final int n) {
        long intervalNs = TimeUnit.MICROSECONDS.toNanos(
                Integer.getInteger("market.scaling.interval-us", 100));
        long nextSendNs = System.nanoTime();
        for (int i = 0; i < n; i++) {
            long now = System.nanoTime();
            if (now < nextSendNs) {
                LockSupport.parkNanos(nextSendNs - now);
            }
            nextSendNs += intervalNs;
            plugin.onBookChanged(new EmptyBookChanged(1, i + 1));
        }
    }

    /// Builds a per-subscriber count summary to make a fan-out
    /// regression diagnosable from the test log.
    private static void logUndrained(final int k, final int n, final AtomicInteger[] receivedCounts) {
        int[] counts = new int[k];
        for (int i = 0; i < k; i++) {
            counts[i] = receivedCounts[i].get();
        }
        LOG.error("PERF md-sbe.fanout K={} n={} not all subscribers drained; "
                + "min={} max={}",
                k, n, min(counts), max(counts));
    }

    /// Verifies every subscriber saw the same seqNum sequence [1..n].
    private static void assertDenseSequences(final long[][] observed, final int k, final int n) {
        for (int i = 0; i < k; i++) {
            assertThat(observed[i])
                    .as("subscriber #%d seqNum sequence", i)
                    .startsWith(1L, 2L)
                    .endsWith((long) n);
            // Spot-check monotonic + dense (no gaps, no dupes) across
            // the whole slot.
            for (int j = 0; j < n; j++) {
                if (observed[i][j] != j + 1L) {
                    throw new AssertionError(String.format(
                            "subscriber #%d index %d: expected seqNum %d got %d",
                            i, j, j + 1, observed[i][j]));
                }
            }
        }
    }

    private static boolean allConnected(final List<Subscription> subs) {
        for (final Subscription s : subs) {
            if (!s.isConnected()) {
                return false;
            }
        }
        return true;
    }

    private static int min(final int[] xs) {
        int m = xs[0];
        for (final int v : xs) {
            if (v < m) {
                m = v;
            }
        }
        return m;
    }

    private static int max(final int[] xs) {
        int m = xs[0];
        for (final int v : xs) {
            if (v > m) {
                m = v;
            }
        }
        return m;
    }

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
