/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.fixp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.perf.fixp.FixpVsFixBenchmark.Rate;
import com.soliscode.market.perf.fixp.FixpVsFixBenchmark.Settings;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.fixp.FixpAcceptor;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fixp.FixpReceived.Kind;
import com.soliscode.market.test.fixp.FixpTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 PERF-2 (design §11, T-0450) on one topology: a FIX 4.4 session and a FIXP session of
/// one firm, configured alike (`fixp-perf`), each driven by [FixpVsFixBenchmark]. The results are
/// logged and written as a Markdown table to `target/perf/fixp-vs-fix-<topology>.md`
/// (`market.perf.output-dir`), for the feature's design §11.
///
/// It asserts what a benchmark can without a machine of its own: nothing unexpected received; at the
/// fixed rate, every trial's requests answered as the mix expects and on schedule, and most trials'
/// p99 from the schedule within N-01's development target.
///
/// Run via: `mvn -pl market-perf-tests verify -Dskip.perf.tests=false -Dit.test='FixpVsFix*IT'`
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class FixpVsFixHarness {

    static final String SYMBOL = "AAPL";
    private static final String ACCEPTOR = "PVMARKET";
    private static final String FIX_COMP_ID = "PVFIX";
    private static final String FIXP_COMP_ID = "PVFIXP";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Logger LOG = LoggerFactory.getLogger(FixpVsFixHarness.class);

    private final String topology;
    private final List<Lane> lanes = new ArrayList<>();

    /// A harness.
    ///
    /// @param topologyArg the topology's name in the results
    FixpVsFixHarness(final String topologyArg) {
        this.topology = topologyArg;
    }

    private static final class SharedPorts {
        private static volatile int oePortValue = -1;
        private static volatile int mdPortValue = -1;

        static synchronized int oePort() {
            if (oePortValue < 0) {
                oePortValue = SharedPortAllocator.allocate();
            }
            return oePortValue;
        }

        static synchronized int mdPort() {
            if (mdPortValue < 0) {
                mdPortValue = SharedPortAllocator.allocate();
            }
            return mdPortValue;
        }
    }

    @DynamicPropertySource
    static void configurePorts(final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", SharedPorts::oePort);
        registry.add("market.market-data.port", SharedPorts::mdPort);
        registry.add("market.metrics.enabled", () -> "false");
    }

    @BeforeAll
    void connect(final @Autowired MarketStateManager marketStateManager,
            final @Autowired TradingScheduler scheduler, final @Autowired FixpAcceptor acceptor,
            final @Autowired VenueClock clock, final @Autowired Environment env) {
        marketStateManager.open();
        scheduler.transition(1, TradingState.CONTINUOUS, AuctionSubPhase.NONE);

        FixTestClient fix = new FixTestClient("localhost",
                env.getRequiredProperty("market.order-entry.port", Integer.class), FIX_COMP_ID, ACCEPTOR);
        fix.start();
        lanes.add(new FixLane(fix, SYMBOL));

        // the venue may run on a test clock: Negotiate's and Establish's timestamps must be within its skew
        FixpTestClient fixp = new FixpTestClient("127.0.0.1", acceptor.localPort(), FIXP_COMP_ID)
                .clock(clock::nanos);
        lanes.add(new FixpLane(fixp, SYMBOL));
        fixp.connect();
        assertThat(fixp.negotiateAndEstablish(TIMEOUT).kind()).as(FIXP_COMP_ID).isEqualTo(Kind.ESTABLISHMENT_ACK);
    }

    @AfterAll
    void disconnect() {
        for (final Lane lane : lanes) {
            lane.close();
        }
    }

    // a healthy run takes about six minutes; a venue wedged at saturation fails it here, its log kept,
    // instead of running on unattended (once 7 hours)
    @Test
    @Timeout(value = 20, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @DisplayName("PERF-2: FIXP/SBE against FIX 4.4, latency at a fixed rate and the highest sustained rate")
    void fixpAgainstFix() throws IOException {
        Settings settings = Settings.fromSystemProperties();
        List<Rate> rates = new FixpVsFixBenchmark(settings).run(lanes);

        String table = FixpVsFixBenchmark.table(topology, rates, settings.p99TargetNanos(), settings.trials());
        LOG.info("PERF fixp-vs-fix results\n{}", table);
        Path dir = Path.of(System.getProperty("market.perf.output-dir", "target/perf"));
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("fixp-vs-fix-" + topology.toLowerCase(Locale.ROOT).replace(' ', '-') + ".md"),
                table, StandardCharsets.UTF_8);

        for (final Lane lane : lanes) {
            assertThat(lane.errors()).as("%s: received unexpectedly", lane.protocol()).isEmpty();
        }
        for (final Rate rate : rates) {
            if (FixpVsFixBenchmark.FIXED.equals(rate.phase())) {
                // below saturation every request is answered as the mix expects, in every trial; only the
                // p99 is voted on, so that one pause of the machine does not decide it
                assertThat(rate.trials()).as("%s at the fixed rate: every trial's requests", rate.protocol())
                        .allSatisfy(trial -> assertThat(trial.failure()).as("%s", trial).isNull());
                assertThat(rate.passed(settings.p99TargetNanos()))
                        .as("%s at the fixed rate: most trials pass (%s)", rate.protocol(), rate.trials()).isTrue();
            }
        }
    }
}
