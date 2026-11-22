/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf;

/// Latency and throughput measurements for one benchmark scenario.
///
/// @param name               human-readable scenario name
/// @param targetOps          configured target orders-per-second
/// @param actualOps          measured throughput (orders / measurement duration)
/// @param totalOrders        number of orders sent during measurement phase
/// @param p50Ms              median round-trip latency in milliseconds
/// @param p95Ms              95th-percentile round-trip latency in milliseconds
/// @param p99Ms              99th-percentile round-trip latency in milliseconds
/// @param p999Ms             99.9th-percentile round-trip latency in milliseconds
/// @param maxMs              maximum observed round-trip latency in milliseconds
public record ScenarioResult(
        String name,
        int targetOps,
        double actualOps,
        long totalOrders,
        double p50Ms,
        double p95Ms,
        double p99Ms,
        double p999Ms,
        double maxMs) {

    static ScenarioResult compute(final String name, final int targetOps, final int measurementSeconds,
                                  final long[] latenciesNs) {
        long total = latenciesNs.length;
        double actualOps = (double) total / measurementSeconds;
        return new ScenarioResult(
                name,
                targetOps,
                actualOps,
                total,
                toMs(latenciesNs[(int) (total * 0.50)]),
                toMs(latenciesNs[(int) (total * 0.95)]),
                toMs(latenciesNs[(int) (total * 0.99)]),
                toMs(latenciesNs[(int) (total * 0.999)]),
                toMs(latenciesNs[(int) total - 1]));
    }

    private static double toMs(final long ns) {
        return ns / 1_000_000.0;
    }
}
