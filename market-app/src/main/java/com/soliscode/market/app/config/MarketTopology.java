/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

/// Deployment topology selector bound from `market.topology` (T-0145 —
/// formerly the `MarketProperties.Topology` nested enum).
public enum MarketTopology {
    /// All layers in one JVM.
    SINGLE_PROCESS,
    /// Multiple processes on a single host (legacy monolithic test profile).
    MULTI_PROCESS_LOCAL,
    /// Feature 026 Phase E2a: Topology B primary process — hosts matching +
    /// session + primary market-data, writes to the Chronicle relay channel.
    MULTI_PROCESS_LOCAL_PRIMARY,
    /// Feature 026 Phase E2a: Topology B relay process — tails the
    /// Chronicle relay channel, hosts only the market-data FIX acceptor.
    MULTI_PROCESS_LOCAL_RELAY,
    /// Distributed across machines (legacy monolithic test profile).
    MULTI_MACHINE,
    /// Phase F (planned): Topology C primary process over Aeron MDC.
    MULTI_MACHINE_PRIMARY,
    /// Phase F (planned): Topology C relay process over Aeron MDC.
    MULTI_MACHINE_RELAY,
    /// T-0093 / F-036: orchestrator-driven launch where the role profile
    /// (e.g. `matching-primary`) supplied via `--spring.profiles.active`
    /// is the source of truth. `MarketApplication.main` skips its
    /// topology-profile injection so the JVM activates only its role's
    /// `@Configuration` classes via the per-role gates. Requires
    /// role-gated transport configs (deferred to T-0091).
    ROLE_DRIVEN
}
