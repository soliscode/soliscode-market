/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

/// T-0266: the scaled-out market-data layer of a deployment whose matching layer is a cluster (ADR
/// 041): `actives` market-data processes, each holding a slot (0 to `actives - 1`) that serves the
/// participants assigned to it in reference data, and `spares` processes that follow the market and
/// take a failed process's slot over. Every process reads every shard's output stream.
///
/// The processes are numbered from 0 and placed on the hosts that declare [RoleSpec#MARKET_DATA],
/// in turn, in the manifest's order: process `n` on the `n mod h`-th of the `h` such hosts. A
/// process's role, as the orchestrator supervises it, is `market-data-<n>`.
///
/// Clients reach a slot through the operator's load balancer: slot `s` at `slotBasePort + s`,
/// forwarded to the port of the process that holds it, `processBasePort + n`. A process's port is
/// open only while it holds a slot.
///
/// @param actives the slots (at least 1)
/// @param spares the spare processes (at least 0)
/// @param processBasePort the FIX market-data port of process 0; process `n` listens on
///   `processBasePort + n` (null: 9900)
/// @param slotBasePort the balancer's port of slot 0 (null: 9800); for the operator's balancer, not
///   used by the venue
/// @param sbe whether the processes publish the SBE feed (null: no); its channels are the overlay's
///   `market.md-sbe.default-plugin.channels`, each process's control-plane port
///   `processBasePort + 100 + n`
///
/// The processes publish FIX market data, and the SBE feed if `sbe`, whatever the overlay says:
/// the overlay leaves market data off, so that the other processes do not start it.
public record MarketDataSpec(int actives, int spares, @Nullable Integer processBasePort,
        @Nullable Integer slotBasePort, @Nullable Boolean sbe) {

    /// The default port of process 0.
    public static final int DEFAULT_PROCESS_BASE_PORT = 9900;
    /// The default balancer port of slot 0.
    public static final int DEFAULT_SLOT_BASE_PORT = 9800;
    /// The most market-data processes a deployment has.
    public static final int MAX_PROCESSES = 64;

    /// Applies the defaults.
    public MarketDataSpec {
        if (processBasePort == null || processBasePort <= 0) {
            processBasePort = DEFAULT_PROCESS_BASE_PORT;
        }
        if (slotBasePort == null || slotBasePort <= 0) {
            slotBasePort = DEFAULT_SLOT_BASE_PORT;
        }
        if (sbe == null) {
            sbe = false;
        }
    }

    /// A layer on the default ports.
    ///
    /// @param activesArg the slots
    /// @param sparesArg the spare processes
    public MarketDataSpec(final int activesArg, final int sparesArg) {
        this(activesArg, sparesArg, null, null, null);
    }

    /// How many processes the layer has.
    ///
    /// @return `actives + spares`
    public int processes() {
        return actives + spares;
    }

    /// The supervised role of process `n`.
    ///
    /// @param n the process
    /// @return `market-data-<n>`
    public static String processRole(final int n) {
        return RoleSpec.MARKET_DATA.wire() + "-" + n;
    }

    /// The process a supervised role names, if it is one of the layer's.
    ///
    /// @param role a supervised role
    /// @return the process number, or -1
    public static int processOf(final String role) {
        String prefix = RoleSpec.MARKET_DATA.wire() + "-";
        if (!role.startsWith(prefix)) {
            return -1;
        }
        try {
            return Integer.parseInt(role.substring(prefix.length()));
        } catch (final NumberFormatException e) {
            return -1;
        }
    }

    /// One of the layer's processes.
    ///
    /// @param number its number
    /// @param host its host
    public record LayerProcess(int number, HostSpec host) {

        /// Its supervised role.
        ///
        /// @return `market-data-<n>`
        public String role() {
            return processRole(number);
        }

        /// Its process id, as the deploy driver names it.
        ///
        /// @return `<host>:market-data-<n>`
        public String processId() {
            return host.id() + ":" + role();
        }
    }

    /// The layer's processes in a manifest, placed on its market-data hosts.
    ///
    /// @param manifest the manifest
    /// @return the processes, by number; empty if it has no layer or no market-data host
    public static List<LayerProcess> processes(final DeploymentManifest manifest) {
        MarketDataSpec spec = manifest.marketData();
        List<HostSpec> hosts = manifest.hosts().stream().filter(h -> h.hasRole(RoleSpec.MARKET_DATA)).toList();
        List<LayerProcess> processes = new ArrayList<>();
        if (spec == null || hosts.isEmpty()) {
            return processes;
        }
        for (int n = 0; n < spec.processes(); n++) {
            processes.add(new LayerProcess(n, hosts.get(n % hosts.size())));
        }
        return processes;
    }
}
