/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.alloc;

import java.util.Collection;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0110 §6 hot-path allocation profiling. Asserts the matching-dispatch
/// thread (Topology A) and the standby relay-drain thread (Topology B/C)
/// allocate zero bytes per matching event after JIT warmup. T-0142 adds
/// the order-lifecycle gate: a full NEW/FILL/REPLACE/CANCEL cycle through
/// `OrderManager` + `ClobMatchingEngine` must also be allocation-free. T-0433 adds Feature 042's
/// binary order-entry path (`FixpCodecAllocationBenchmark`, PERF-1).
///
/// Drives the JMH benchmarks `MatchingThreadHotPath` and
/// `RelayDrainThreadHotPath` (both in `market-perf-tests/src/main/java`
/// so the JMH annotation processor picks them up) under the built-in
/// `gc` profiler, then reads back `gc.alloc.rate.norm` and fails if it
/// is non-zero.
///
/// **Invocation:**
///
/// ```
/// mvn -pl market-perf-tests verify \
///     -Dskip.perf.tests=false \
///     -Dit.test=HotPathAllocationProfilingIT \
///     -Djacoco.check.skip=true
/// ```
@Tag("allocation")
public class HotPathAllocationProfilingIT {

    /// Allocation budget, in bytes per operation. Handoff §6 calls for
    /// `0 B/op`. JMH's own `gc.alloc.rate.norm` measurement has a
    /// framework-induced floor (timing scaffolding, iteration accounting)
    /// that surfaces as `≈ 10⁻⁴` B/op even on pure-primitive hot paths.
    /// The smallest possible Java heap object is 16 bytes; any value
    /// below 1 B/op categorically cannot represent a per-event allocation.
    /// We assert `< 1.0 B/op` as the operational form of the handoff's
    /// zero-allocation gate. Anything above this would be 1+ real
    /// allocations per ~1 ops — root-cause and fix per handoff §6.
    private static final double ALLOC_BYTES_PER_OP_BUDGET = 1.0;

    /// Creates the IT instance; JMH benchmarks are stateless static-name
    /// references — no state on the IT itself.
    public HotPathAllocationProfilingIT() {
        // intentionally empty
    }

    @Test
    void matchingThreadHotPathAllocatesZeroBytesPerOp() throws Exception {
        Collection<RunResult> results = runBenchmarks(MatchingThreadHotPath.class.getName());
        // T-0116 added a `fanOutTrade` @Benchmark alongside the original
        // `fanOut` (BookDelta) — assert every benchmark on the class clears
        // the operational zero-allocation floor.
        assertThat(results).isNotEmpty();
        for (final RunResult result : results) {
            double allocPerOp = allocBytesPerOp(result);
            assertThat(allocPerOp)
                    .as("matchingThreadHotPath '%s' gc.alloc.rate.norm "
                            + "(observed=%s B/op, budget=%s B/op)",
                            result.getPrimaryResult().getLabel(),
                            allocPerOp, ALLOC_BYTES_PER_OP_BUDGET)
                    .isLessThan(ALLOC_BYTES_PER_OP_BUDGET);
        }
    }

    @Test
    void orderLifecycleAllocatesZeroBytesPerOp() throws Exception {
        // T-0142: NEW → FILL → NEW → REPLACE → CANCEL through
        // OrderManager + ClobMatchingEngine with pre-sized event pools.
        Collection<RunResult> results =
                runBenchmarks(OrderLifecycleAllocationBenchmark.class.getName());
        assertThat(results).isNotEmpty();
        for (final RunResult result : results) {
            double allocPerOp = allocBytesPerOp(result);
            assertThat(allocPerOp)
                    .as("orderLifecycle '%s' gc.alloc.rate.norm "
                            + "(observed=%s B/op, budget=%s B/op)",
                            result.getPrimaryResult().getLabel(),
                            allocPerOp, ALLOC_BYTES_PER_OP_BUDGET)
                    .isLessThan(ALLOC_BYTES_PER_OP_BUDGET);
        }
    }

    @Test
    void fixpBinaryOrderEntryAllocatesZeroBytesPerOp() throws Exception {
        // T-0433 (Feature 042 PERF-1): a FIXP round trip over loopback, the frame read, decoded to its
        // view, a report encoded, stored and written at the connection's cursor.
        Collection<RunResult> results = runBenchmarks(FixpCodecAllocationBenchmark.class.getName());
        assertThat(results).isNotEmpty();
        for (final RunResult result : results) {
            double allocPerOp = allocBytesPerOp(result);
            assertThat(allocPerOp)
                    .as("fixpBinaryOrderEntry '%s' gc.alloc.rate.norm "
                            + "(observed=%s B/op, budget=%s B/op)",
                            result.getPrimaryResult().getLabel(),
                            allocPerOp, ALLOC_BYTES_PER_OP_BUDGET)
                    .isLessThan(ALLOC_BYTES_PER_OP_BUDGET);
        }
    }

    @Test
    void relayDrainThreadHotPathAllocatesZeroBytesPerOp() throws Exception {
        Collection<RunResult> results = runBenchmarks(RelayDrainThreadHotPath.class.getName());
        assertThat(results).isNotEmpty();
        for (final RunResult result : results) {
            double allocPerOp = allocBytesPerOp(result);
            assertThat(allocPerOp)
                    .as("relayDrainThreadHotPath '%s' gc.alloc.rate.norm "
                            + "(observed=%s B/op, budget=%s B/op)",
                            result.getPrimaryResult().getLabel(),
                            allocPerOp, ALLOC_BYTES_PER_OP_BUDGET)
                    .isLessThan(ALLOC_BYTES_PER_OP_BUDGET);
        }
    }

    private static Collection<RunResult> runBenchmarks(final String benchmarkClassName) throws Exception {
        Options opts = new OptionsBuilder()
                .include(benchmarkClassName)
                .shouldFailOnError(true)
                .addProfiler("gc")
                .jvmArgsAppend(
                        "--enable-preview",
                        "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
                        "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
                        "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
                        "--add-opens=java.base/java.lang=ALL-UNNAMED")
                .build();
        return new Runner(opts).run();
    }

    /// Extracts `gc.alloc.rate.norm` (bytes per op) from a JMH `RunResult`.
    /// Throws `AssertionError` if the profiler did not report the metric
    /// (a configuration error worth failing on rather than silently passing).
    @SuppressWarnings("rawtypes") // JMH's getSecondaryResults() returns raw Result map
    private static double allocBytesPerOp(final RunResult result) {
        Map<String, Result> secondary = result.getSecondaryResults();
        Result alloc = secondary.get("gc.alloc.rate.norm");
        if (alloc == null) {
            throw new AssertionError(
                    "JMH gc.alloc.rate.norm counter missing — "
                            + "is the gc profiler enabled? Available secondary results: "
                            + secondary.keySet());
        }
        return alloc.getScore();
    }
}
