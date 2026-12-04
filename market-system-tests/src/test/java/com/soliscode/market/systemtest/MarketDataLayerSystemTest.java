/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.ResumingMarketDataClient;
import com.soliscode.market.test.marketdata.SbeLineListener;
import com.soliscode.market.test.marketdata.SlotForwarder;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0266 — the scaled-out market-data layer of an orchestrated Topology C venue with two matching
/// shards: three active market-data processes, each holding a slot, and a spare, all reading both
/// shards' output streams, behind a port per slot ([SlotForwarder], the operator's balancer here).
///
/// 1. **The book.** A participant of each slot logs on through its slot's port and subscribes; a
///    resting order's book reaches the subscribers of its instrument, AAPL on shard 0 and MSFT on
///    shard 1.
/// 2. **Failover.** The holder of slot 0, which also publishes the SBE feed's line A, is killed.
///    The coordinator gives the slot to the spare. Slot 0's participant connects again, without
///    resetting its sequence numbers: the session goes on (no sequence error, the gap gap-filled),
///    its subscription resumes without being sent again, and the book is the same. Line A goes on
///    from the spare with no repeat and numbers continuing from the shard's, and lines A and B
///    together have no gap.
/// 3. **Scale-up.** The layer goes from three slots to four: only the new process starts, the
///    others keep their pids and their sessions, and the new slot gets a holder.
/// 4. **Scale-down refused.** Back to three slots is refused while a participant is assigned slot 3.
@Tag("system")
class MarketDataLayerSystemTest {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataLayerSystemTest.class);

    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(300);
    private static final Duration TIMEOUT = Duration.ofSeconds(90);
    private static final Pattern SLOT = Pattern.compile("\"slot\"\\s*:\\s*(\\d+)\\s*,\\s*\"process\"\\s*:\\s*(-?\\d+)");
    private static final int LIVE_A_STREAM = 1;
    private static final int LIVE_B_STREAM = 2;
    private static final int LINE_STRIDE = 100;
    private static final String VENUE = "TESTMARKET";

    private static final List<String> FIXED_PROCESSES = List.of(
        "host-1:session-active", "host-1:admin-active", "host-1:matching-member", "host-2:matching-member",
        "host-3:matching-member", "host-3:aggregation-replica");
    private static final List<String> MARKET_DATA_PROCESSES = List.of(
        "host-1:market-data-0", "host-2:market-data-1", "host-3:market-data-2", "host-1:market-data-3",
        "host-2:market-data-4");

    private final Path workDir = Path.of("/tmp/market-data-layer-orchestrated");
    private @Nullable MediaDriver mediaDriver;
    private @Nullable Aeron aeron;
    private @Nullable OrchestratorProcessFixture orchestrator;
    private @Nullable SlotForwarder forwarder;
    private final List<AutoCloseable> closeables = new ArrayList<>();
    private int processBasePort;
    private int slotBasePort;

    @BeforeEach
    void setUp() throws IOException {
        OrchestratedVenue.cleanWorkDir(workDir);
        mediaDriver = OrchestratedVenue.launchDriver("market-data-layer");
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver().aeronDirectoryName()));
    }

    @AfterEach
    void teardown() {
        for (final AutoCloseable closeable : closeables) {
            try {
                closeable.close();
            } catch (final Exception ignored) {
                // best effort
            }
        }
        SlotForwarder f = forwarder;
        if (f != null) {
            f.close();
        }
        OrchestratorProcessFixture fixture = orchestrator;
        if (fixture != null) {
            List<String> all = new ArrayList<>(FIXED_PROCESSES);
            all.addAll(MARKET_DATA_PROCESSES);
            OrchestratedVenue.stopAll(fixture, all);
            fixture.close();
        }
        Aeron client = aeron;
        if (client != null) {
            client.close();
        }
        MediaDriver driver = mediaDriver;
        if (driver != null) {
            driver.close();
        }
    }

    @Test
    @DisplayName("the layer serves its slots survives a holders loss and scales")
    void theLayerServesItsSlotsSurvivesAHoldersLossAndScales() throws Exception {
        MediaDriver driver = driver();
        int orderEntryPort = SharedPortAllocator.allocate();
        processBasePort = freeBlock(110);
        slotBasePort = freeBlock(4);
        int lineAPort = SharedPortAllocator.allocate();
        int lineBPort = SharedPortAllocator.allocate();
        String lineA = "aeron:udp?endpoint=127.0.0.1:" + lineAPort;
        String lineB = "aeron:udp?endpoint=127.0.0.1:" + lineBPort;
        Path overlay = workDir.resolve("overlay.yml");
        Files.writeString(overlay, overlay(orderEntryPort, driver.aeronDirectoryName(), lineA, lineB));
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", "topology-c-market-data-layer.yaml"))
            .marketAppJar(OrchestratedVenue.bootJar("market-app"))
            .orchestratorJar(OrchestratedVenue.bootJar("market-orchestrator"))
            .workDir(workDir)
            .configOverlay(overlay)
            .token("actives", "3")
            .token("processBasePort", Integer.toString(processBasePort))
            .token("slotBasePort", Integer.toString(slotBasePort))
            .coordinatorPort(SharedPortAllocator.allocate())
            .agentHost("host-1", SharedPortAllocator.allocate())
            .agentHost("host-2", SharedPortAllocator.allocate())
            .agentHost("host-3", SharedPortAllocator.allocate())
            .coordinatorProperty("market.orchestrator.coordinator.aeron-base-port",
                String.valueOf(OrchestratedVenue.aeronBasePort()))
            .coordinatorProperty("market.orchestrator.coordinator.transport-root",
                workDir.resolve("transport").toString())
            .start();
        orchestrator = fixture;

        // The SBE feed's lines, both shards'.
        SbeLineListener a0 = line(lineA, LIVE_A_STREAM);
        SbeLineListener b0 = line(lineB, LIVE_B_STREAM);
        SbeLineListener a1 = line(lineA, LIVE_A_STREAM + LINE_STRIDE);
        SbeLineListener b1 = line(lineB, LIVE_B_STREAM + LINE_STRIDE);

        OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture), DEPLOY_TIMEOUT);
        await(() -> holders(fixture).size() == 3 && holders(fixture).values().stream().allMatch(p -> p >= 0),
            DEPLOY_TIMEOUT, "every slot bound");
        LOG.info("Market-data slots: {}", holders(fixture));
        forwarder = new SlotForwarder("127.0.0.1", slotBasePort, 4, slot -> {
            Integer process = holders(fixture).get(slot);
            return process == null || process < 0 ? -1 : processBasePort + process;
        });

        // 1. Each slot's participant logs on through its slot, and subscribes.
        ResumingMarketDataClient md0 = mdClient("MD0", 0);
        ResumingMarketDataClient md1 = mdClient("MD1", 1);
        ResumingMarketDataClient md2 = mdClient("MD2", 2);
        md0.subscribe("AAPL");
        md1.subscribe("AAPL");
        md2.subscribe("MSFT");
        assertThat(md0.awaitSnapshot("AAPL", TIMEOUT)).as("MD0's first AAPL snapshot").isNotNull();
        assertThat(md2.awaitSnapshot("MSFT", TIMEOUT)).as("MD2's first MSFT snapshot").isNotNull();
        assertThat(mdClientRefused("MD3", 0)).as("a participant of another slot, on slot 0's port").isTrue();

        OrchestratedVenue.awaitListening(orderEntryPort, TIMEOUT);
        ArtioFixTestClient trader = trader(orderEntryPort, driver);
        warmUp(trader);
        acknowledged(trader, order("AAPL", '1', "100", "7"));
        acknowledged(trader, order("MSFT", '1', "50", "3"));
        assertThat(awaitBook(md0, "AAPL", "100")).as("MD0 sees AAPL's resting bid").isTrue();
        assertThat(awaitBook(md1, "AAPL", "100")).as("MD1 sees AAPL's resting bid").isTrue();
        assertThat(awaitBook(md2, "MSFT", "50")).as("MD2 sees MSFT's resting bid (shard 1)").isTrue();
        await(() -> a0.last() > 0 && b0.last() > 0 && a1.last() > 0, TIMEOUT, "both lines of each shard");
        assertThat(a0.last()).as("lines A and B number alike").isEqualTo(b0.last());

        // 2. The holder of slot 0 (line A) dies; the spare takes the slot.
        int lostProcess = holders(fixture).get(0);
        String lost = MARKET_DATA_PROCESSES.get(lostProcess);
        long lastBefore = a0.last();
        int logonsBefore = md0.logons();
        Map<String, Long> pids = OrchestratedVenue.pids(fixture, List.of(lost));
        OrchestratedVenue.kill(pids.get(lost));
        await(() -> !md0.connected(), TIMEOUT, "MD0's connection to go");
        await(() -> {
            Integer holder = holders(fixture).get(0);
            return holder != null && holder >= 0 && holder != lostProcess;
        }, TIMEOUT, "slot 0 to have another holder");
        LOG.info("Market-data slots after the loss of process {}: {}", lostProcess, holders(fixture));
        md0.clearSnapshots();
        await(() -> md0.connect("127.0.0.1", slotBasePort, false, Duration.ofSeconds(5)), TIMEOUT,
            "MD0 logged on again, without a reset");
        assertThat(md0.logons()).isEqualTo(logonsBefore + 1);
        FixView resumed = md0.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(resumed).as("MD0's subscription resumed, not sent again").isNotNull();
        assertThat(awaitBook(md0, resumed, "AAPL", "100")).as("the book is the same").isTrue();
        assertThat(md0.sequenceErrors()).as("messages below the next expected (the session reset)").isZero();
        awaitQuietly(() -> md0.gapFills() > 0, Duration.ofSeconds(10));
        LOG.info("MD0 after the failover: venue Logon at {}, {} resend requests, {} gap fills, next expected {}",
            md0.lastLogonSeqNum(), md0.resendRequests(), md0.gapFills(), md0.expectedInbound());
        assertThat(md0.resendRequests()).as("MD0 asked for the numbers the spare skipped").isPositive();
        assertThat(md0.gapFills()).as("the numbers the spare skipped, gap-filled").isPositive();

        // A new order after the failover (the instrument's top price is 100): the level grows to 9.
        acknowledged(trader, order("AAPL", '1', "100", "2"));
        assertThat(awaitSize(md0, "AAPL", "9")).as("MD0 sees a new order after the failover").isTrue();
        await(() -> a0.last() > lastBefore + 1 && b0.last() >= a0.last(), TIMEOUT, "line A from the spare");
        assertThat(a0.repeats()).as("line A: a number not above the one before").isZero();
        assertThat(b0.repeats()).as("line B: a number not above the one before").isZero();
        TreeSet<Long> feed = new TreeSet<>(a0.seqNums());
        feed.addAll(b0.seqNums());
        assertThat(feed.last() - feed.first() + 1).as("lines A and B together: no gap").isEqualTo(feed.size());
        LOG.info("Line A of shard 0: {} messages, {} gaps (covered by line B), last {}", a0.seqNums().size(),
            a0.gaps(), a0.last());

        // 3. Scale-up: a fourth slot; only the new process starts.
        Map<String, Long> running = OrchestratedVenue.pids(fixture, MARKET_DATA_PROCESSES.subList(0, 4));
        int md1Logons = md1.logons();
        String deploy = applyLayer(fixture, 4);
        assertThat(deploy).as("a deploy of the new process").isNotBlank();
        OrchestratedVenue.awaitDeployCompleted(fixture, deploy, DEPLOY_TIMEOUT);
        await(() -> holders(fixture).size() == 4 && holders(fixture).get(3) >= 0, TIMEOUT, "slot 3 bound");
        assertThat(OrchestratedVenue.pids(fixture, MARKET_DATA_PROCESSES.subList(0, 4)))
            .as("the other processes, not restarted").isEqualTo(running);
        assertThat(md1.connected() && md1.logons() == md1Logons).as("MD1's session, undisturbed").isTrue();
        ResumingMarketDataClient md3 = mdClient("MD3", 3);
        md3.subscribe("AAPL");
        assertThat(md3.awaitSnapshot("AAPL", TIMEOUT)).as("slot 3's participant served").isNotNull();

        // 4. Back to three slots: refused, MD3 is assigned slot 3.
        String refused = applyLayerExpectingRefusal(fixture, 3);
        assertThat(refused).contains("MD3").contains("slot 3");
    }

    private ResumingMarketDataClient mdClient(final String compId, final int slot) {
        ResumingMarketDataClient client = new ResumingMarketDataClient(compId, VENUE);
        closeables.add(client);
        await(() -> client.connect("127.0.0.1", slotBasePort + slot, true, Duration.ofSeconds(5)), TIMEOUT,
            compId + " logged on through slot " + slot);
        return client;
    }

    private boolean mdClientRefused(final String compId, final int slot) {
        try (ResumingMarketDataClient client = new ResumingMarketDataClient(compId, VENUE)) {
            return !client.connect("127.0.0.1", slotBasePort + slot, true, Duration.ofSeconds(3));
        }
    }

    private static boolean awaitBook(final ResumingMarketDataClient client, final String symbol, final String bid) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            FixView snapshot = client.awaitSnapshot(symbol, Duration.ofSeconds(1));
            if (snapshot != null && awaitBook(client, snapshot, symbol, bid)) {
                return true;
            }
        }
        return false;
    }

    private static boolean awaitBook(final ResumingMarketDataClient client, final FixView snapshot,
            final String symbol, final String bid) {
        return snapshot.isSetField(FixTags.NO_MD_ENTRIES) && snapshot.getInt(FixTags.NO_MD_ENTRIES) > 0
            && snapshot.isSetField(FixTags.MD_ENTRY_PX) && Double.parseDouble(snapshot.getString(FixTags.MD_ENTRY_PX))
                == Double.parseDouble(bid);
    }

    private static boolean awaitSize(final ResumingMarketDataClient client, final String symbol, final String size) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            FixView snapshot = client.awaitSnapshot(symbol, Duration.ofSeconds(1));
            if (snapshot != null && snapshot.isSetField(FixTags.MD_ENTRY_SIZE)
                    && Double.parseDouble(snapshot.getString(FixTags.MD_ENTRY_SIZE)) == Double.parseDouble(size)) {
                return true;
            }
        }
        return false;
    }

    private SbeLineListener line(final String channel, final int streamId) {
        Aeron client = aeron;
        if (client == null) {
            throw new IllegalStateException("no Aeron client");
        }
        SbeLineListener listener = new SbeLineListener(client, channel, streamId);
        closeables.add(listener);
        return listener;
    }

    private ArtioFixTestClient trader(final int orderEntryPort, final MediaDriver driver) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", orderEntryPort, "TESTOE1", VENUE,
            ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, driver.aeronDirectoryName());
        closeables.add(client::stop);
        client.libraryStreamIds(13, 14); // the session engine's library streams
        client.start();
        client.awaitLogon(TIMEOUT);
        return client;
    }

    /// Past the session's per-logon window (T-0123), in which an order sent just after the Logon
    /// can be dropped: a bid above the instrument's top price, refused, so that it leaves the books
    /// as they are, until its execution report arrives.
    private static void warmUp(final ArtioFixTestClient trader) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            String clOrdId = "warm-up-" + attempt + "-" + System.nanoTime();
            trader.send(ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("101").build());
            try {
                trader.awaitExecReport(clOrdId, Duration.ofSeconds(10));
                return;
            } catch (final RuntimeException e) {
                LOG.warn("Warm-up order {} not answered (T-0123 logon window): {}", attempt, e.toString());
            }
        }
        throw new IllegalStateException("no warm-up order answered");
    }

    /// Sends an order and waits for its acknowledgement.
    private static void acknowledged(final ArtioFixTestClient trader, final NewOrderSingleEncoder order) {
        String clOrdId = order.clOrdIDAsString();
        trader.send(order);
        assertThat(trader.awaitExecReport(clOrdId, TIMEOUT).getChar(FixTags.EXEC_TYPE)).as("order " + clOrdId)
            .isEqualTo('0');
    }

    private static NewOrderSingleEncoder order(final String symbol, final char side, final String price,
            final String quantity) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(symbol + "-" + System.nanoTime()).symbol(symbol)
            .side(side).orderType('2').quantity(quantity).price(price).build();
    }

    /// Each slot's holder (-1: none), from the coordinator.
    static Map<Integer, Integer> holders(final OrchestratorProcessFixture fixture) {
        String slots = OrchestratedVenue.get(fixture.coordinatorBaseUrl() + "/coordinator/v1/market-data/slots",
            fixture.bearerToken());
        Map<Integer, Integer> holders = new java.util.TreeMap<>();
        Matcher matcher = SLOT.matcher(slots);
        while (matcher.find()) {
            holders.put(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)));
        }
        return holders;
    }

    /// Applies the manifest with `actives` slots, deploying the market-data role only.
    private String applyLayer(final OrchestratorProcessFixture fixture, final int actives) throws IOException {
        String response = postLayer(fixture, actives);
        Matcher id = Pattern.compile("\"deployId\"\\s*:\\s*\"([^\"]*)\"").matcher(response);
        if (!id.find()) {
            throw new IllegalStateException("manifest not applied: " + response);
        }
        return id.group(1);
    }

    private String applyLayerExpectingRefusal(final OrchestratorProcessFixture fixture, final int actives)
            throws IOException {
        String response = postLayer(fixture, actives);
        assertThat(response).as("the coordinator's answer").contains("manifest_invalid");
        return response;
    }

    private String postLayer(final OrchestratorProcessFixture fixture, final int actives) throws IOException {
        String manifest = Files.readString(fixture.manifestPath()).replaceFirst("actives: \\d+", "actives: " + actives);
        Path resized = workDir.resolve("manifest-" + actives + ".yaml");
        Files.writeString(resized, manifest);
        return OrchestratedVenue.applyManifestFile(fixture, resized, List.of("market-data"));
    }

    private static void await(final BooleanSupplier condition, final Duration timeout, final String what) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("timed out waiting for " + what);
            }
            LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
        }
    }

    private static void awaitQuietly(final BooleanSupplier condition, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
        }
    }

    /// A free block of consecutive ports.
    static int freeBlock(final int size) {
        for (int attempt = 0; attempt < 50; attempt++) {
            int base = 20_000 + (int) (Math.random() * 20_000);
            boolean free = true;
            for (int port = base; port < base + size && free; port++) {
                try (ServerSocket probe = new ServerSocket(port)) {
                    probe.setReuseAddress(true);
                } catch (final IOException e) {
                    free = false;
                }
            }
            if (free) {
                return base;
            }
        }
        throw new IllegalStateException("no free block of " + size + " ports");
    }

    /// The venue's overlay with MSFT on shard 1, the participants' market-data sessions (MD0 to MD3
    /// on slots 0 to 3) and the SBE feed's channels; market data stays off for the processes that
    /// are not the layer's (the orchestrator turns it on in the layer's).
    static String overlay(final int orderEntryPort, final String aeronDirectory, final String lineA,
            final String lineB) {
        String overlay = OrchestratedVenue.overlay(orderEntryPort, SharedPortAllocator.allocate(), aeronDirectory);
        String aapl = "      shard: 0\n";
        int at = overlay.indexOf(aapl);
        overlay = overlay.substring(0, at + aapl.length())
            + "    - { id: 2, symbol: MSFT, tick: \"0.0001\", lowest-price: \"0.0001\", highest-price: \"100\", "
            + "min-qty: 1, max-qty: 1000000, lot-size: 1, shard: 1 }\n"
            + overlay.substring(at + aapl.length());
        String sessions = "      sessions:\n";
        int firm = overlay.indexOf(sessions);
        StringBuilder md = new StringBuilder();
        for (int slot = 0; slot < 4; slot++) {
            md.append("        - { target-comp-id: MD").append(slot).append(", heartbeat-interval: 30, ")
                .append("session-type: MARKET_DATA, market-data-slot: ").append(slot).append(" }\n");
        }
        overlay = overlay.substring(0, firm + sessions.length()) + md + overlay.substring(firm + sessions.length());
        overlay = overlay.replace("    market-data: [SNAPSHOT]\n", "    market-data: [SNAPSHOT]\n")
            .replace("  md-fix:\n    enabled: false\n", "  md-fix:\n    enabled: false\n"
                + "  md-sbe:\n"
                + "    enabled: false\n"
                + "    default-plugin:\n"
                + "      channels:\n"
                + "        live-a: \"" + lineA + "\"\n"
                + "        live-a-stream-id: " + LIVE_A_STREAM + "\n"
                + "        live-b: \"" + lineB + "\"\n"
                + "        live-b-stream-id: " + LIVE_B_STREAM + "\n");
        return overlay;
    }

    private MediaDriver driver() {
        MediaDriver driver = mediaDriver;
        if (driver == null) {
            throw new IllegalStateException("no media driver");
        }
        return driver;
    }
}
