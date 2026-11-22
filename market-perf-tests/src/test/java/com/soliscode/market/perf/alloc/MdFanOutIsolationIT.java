/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.alloc;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0143 / ADR-033 acceptance driver — runs [MdFanOutIsolationBenchmark]
/// across both listener-cost parameters and asserts the matching-thread
/// boundary cost (`MdEventChannel` transport send) is **insensitive** to
/// the broker listener's per-event cost on the MD event pump thread:
///
///   1. both parameterisations stay under an absolute per-send budget
///      three orders of magnitude below the slow listener's 1 ms/event;
///   2. the slow-listener score is within a small multiple of the
///      fast-listener score (no latency inheritance across the channel).
///
/// **Invocation:**
///
/// ```
/// mvn -pl market-perf-tests verify \
///     -Dskip.perf.tests=false \
///     -Dit.test=MdFanOutIsolationIT \
///     -Djacoco.check.skip=true
/// ```
@Tag("perf")
public class MdFanOutIsolationIT {

    private static final Logger LOG = LoggerFactory.getLogger(MdFanOutIsolationIT.class);

    /// Absolute budget per matching-thread emission. Generous (the
    /// quiescent cost is tens of nanoseconds); the slow listener parks
    /// 1,000,000 ns per event, so any latency inheritance across the
    /// channel blows through this immediately.
    private static final double SEND_BUDGET_NS = 2_000.0;

    /// Maximum allowed slow/fast score ratio. The slow-listener arm runs
    /// against a saturated channel (fail-fast offers), which is on the
    /// same order as a successful claim+populate+offer.
    private static final double MAX_SLOW_FAST_RATIO = 10.0;

    /// Creates the IT instance.
    public MdFanOutIsolationIT() {
        // intentionally empty
    }

    @Test
    void matchingThreadEmissionIsInsensitiveToListenerCost() throws Exception {
        Options opts = new OptionsBuilder()
                .include(MdFanOutIsolationBenchmark.class.getName())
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
        assertThat(results).hasSize(2);

        Map<String, Double> scoreByParam = new HashMap<>();
        for (final RunResult result : results) {
            String park = result.getParams().getParam("listenerParkMicros");
            double avgNs = result.getPrimaryResult().getScore();
            scoreByParam.put(park, avgNs);
            LOG.info("PERF md.fanout.isolation listenerParkMicros={} avg={} ns/op", park, avgNs);
        }

        Double fast = scoreByParam.get("0");
        Double slow = scoreByParam.get("1000");
        assertThat(fast).as("fast-listener score present").isNotNull();
        assertThat(slow).as("slow-listener score present").isNotNull();

        assertThat(fast)
                .as("producer send with fast listener (observed=%s ns, budget=%s ns)",
                        fast, SEND_BUDGET_NS)
                .isLessThan(SEND_BUDGET_NS);
        assertThat(slow)
                .as("producer send with 1ms/event listener (observed=%s ns, budget=%s ns)"
                        + " — must not inherit listener latency across the channel",
                        slow, SEND_BUDGET_NS)
                .isLessThan(SEND_BUDGET_NS);
        assertThat(slow / fast)
                .as("slow/fast ratio (slow=%s ns, fast=%s ns)", slow, fast)
                .isLessThan(MAX_SLOW_FAST_RATIO);
    }
}
