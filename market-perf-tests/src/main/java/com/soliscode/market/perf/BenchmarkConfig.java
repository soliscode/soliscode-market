/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf;

/// Configuration for a benchmark run, sourced from system properties.
///
/// All parameters have defaults suitable for a quick smoke-run. Pass
/// `-D<key>=<value>` on the command line to override any value.
///
/// @param ordersPerSecond  target send rate (default 500)
/// @param warmupSeconds    warmup phase duration — results are discarded (default 10)
/// @param measurementSeconds  measurement phase duration (default 30)
/// @param instrumentCount  number of instruments to use from the 5 configured in the
///                         benchmark profile (1–5, default 1)
/// @param sessionCount     number of concurrent FIX sessions (1–4, default 1)
/// @param outputFormat     "json" or "csv" (default "json")
/// @param outputPath       path for the results file (default "benchmark-results.json")
public record BenchmarkConfig(
        int ordersPerSecond,
        int warmupSeconds,
        int measurementSeconds,
        int instrumentCount,
        int sessionCount,
        String outputFormat,
        String outputPath) {

    static BenchmarkConfig fromSystemProperties() {
        String fmt = prop("benchmark.format", "json");
        String defaultExt = fmt.equalsIgnoreCase("csv") ? "csv" : "json";
        return new BenchmarkConfig(
                intProp("benchmark.ops",         500),
                intProp("benchmark.warmup",       10),
                intProp("benchmark.duration",     30),
                intProp("benchmark.instruments",   1),
                intProp("benchmark.sessions",      1),
                fmt,
                prop("benchmark.output", "benchmark-results." + defaultExt));
    }

    private static int intProp(final String key, final int dflt) {
        String v = System.getProperty(key);
        return v != null ? Integer.parseInt(v) : dflt;
    }

    private static String prop(final String key, final String dflt) {
        String v = System.getProperty(key);
        return v != null ? v : dflt;
    }
}
