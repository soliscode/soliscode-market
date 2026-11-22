/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.alloc;

import java.util.Collection;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0112 driver IT — runs `BrokerPathBenchmark` (JMH benchmark in
/// `src/main/java`) and emits a `PERF` line so the same downstream
/// log-parsing tooling that handles `MarketDataLatencyIT` /
/// `SustainedThroughputIT` can ingest the result.
///
/// The benchmark exercises `broker → DepthCacheUpdater + bridge →
/// MdFixWriter.drainPending() → captured sink` and reports end-to-end
/// ns/op for the primary's hot path producing one FIX 35=X frame
/// (exclusive of socket I/O).
///
/// **Invocation:**
///
/// ```
/// mvn -pl market-perf-tests verify \
///     -Dskip.perf.tests=false \
///     -Dit.test=BrokerPathLatencyIT \
///     -Djacoco.check.skip=true
/// ```
@Tag("perf")
public class BrokerPathLatencyIT {

    private static final Logger LOG = LoggerFactory.getLogger(BrokerPathLatencyIT.class);

    /// Upper bound on the broker → writer-drain path latency. Generous;
    /// the goal of this IT is regression-detection, not microbenchmark
    /// reporting. Tighten if/when the T-0109 baseline is replayed.
    private static final double LATENCY_BUDGET_NS = 50_000.0;

    /// Creates the IT instance.
    public BrokerPathLatencyIT() {
        // intentionally empty
    }

    @Test
    void brokerPathLatencyIsWithinBudget() throws Exception {
        Options opts = new OptionsBuilder()
                .include(BrokerPathBenchmark.class.getName())
                .shouldFailOnError(true)
                .warmupIterations(3)
                .warmupTime(TimeValue.seconds(1))
                .measurementIterations(3)
                .measurementTime(TimeValue.seconds(1))
                .forks(1)
                .jvmArgsAppend(
                        "--enable-preview",
                        "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
                        "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
                        "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
                        "--add-opens=java.base/java.lang=ALL-UNNAMED")
                .build();
        Collection<RunResult> results = new Runner(opts).run();
        assertThat(results).hasSize(1);
        RunResult result = results.iterator().next();
        Result<?> primary = result.getPrimaryResult();
        double avgNs = primary.getScore();

        LOG.info("PERF broker.path n={} avg={} ns scoreUnit={} confidence95=({}..{})",
                primary.getSampleCount(), avgNs, primary.getScoreUnit(),
                primary.getScoreConfidence()[0], primary.getScoreConfidence()[1]);

        assertThat(avgNs)
                .as("BrokerPathBenchmark average (observed=%s ns/op, budget=%s ns/op)",
                        avgNs, LATENCY_BUDGET_NS)
                .isLessThan(LATENCY_BUDGET_NS);
    }
}
