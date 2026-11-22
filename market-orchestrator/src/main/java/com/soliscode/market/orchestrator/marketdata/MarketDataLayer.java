/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.marketdata;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.agentclient.AgentClient;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.MarketDataSpec;

/// T-0266 — what changes when a manifest changes the market-data layer's size.
///
/// - **Refusal.** A manifest that removes a slot still serving participants is refused, naming
///   them ([#refusals]): they are first assigned other slots in reference data (their session
///   state is per participant, so it follows them).
/// - **Scale-up.** Only the processes the new manifest adds are deployed ([#added]); the others
///   keep running and keep their sessions. The binder gives the new slots their holders.
/// - **Scale-down.** The processes the new manifest drops are stopped ([#stopRemoved]); the
///   binder removes the dropped slots' bindings and rebinds any slot a stopped process held.
public final class MarketDataLayer {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataLayer.class);

    private final AgentClient agent;
    private final Function<Path, Map<String, Integer>> participants;

    /// Creates the layer's change handling.
    ///
    /// @param agentArg stops the dropped processes
    /// @param participantsArg each participant's slot, read from a config overlay
    public MarketDataLayer(final AgentClient agentArg, final Function<Path, Map<String, Integer>> participantsArg) {
        this.agent = agentArg;
        this.participants = participantsArg;
    }

    /// Why a manifest cannot replace the current one: the participants of the slots it removes.
    ///
    /// @param previous the current manifest, or `null`
    /// @param next the new manifest
    /// @return the refusals; empty if it can
    public List<String> refusals(final @Nullable DeploymentManifest previous, final DeploymentManifest next) {
        int before = previous == null || previous.marketData() == null ? 0 : previous.marketData().actives();
        int after = next.marketData() == null ? 0 : next.marketData().actives();
        if (after >= before) {
            return List.of();
        }
        List<String> refusals = new ArrayList<>();
        Map<String, Integer> assigned = participants.apply(Path.of(next.artifact().configOverlay()));
        for (final Map.Entry<String, Integer> participant : assigned.entrySet()) {
            if (participant.getValue() >= after && participant.getValue() < before) {
                refusals.add("market-data participant " + participant.getKey() + " is assigned slot "
                    + participant.getValue() + ", which this manifest removes (marketData.actives " + before + " → "
                    + after + "): assign it another slot first");
            }
        }
        return refusals;
    }

    /// The layer's processes `next` has that `previous` has not, by process id.
    ///
    /// @param previous the current manifest, or `null`
    /// @param next the new manifest
    /// @return their process ids
    public Set<String> added(final @Nullable DeploymentManifest previous, final DeploymentManifest next) {
        Set<String> before = new HashSet<>();
        if (previous != null) {
            MarketDataSpec.processes(previous).forEach(p -> before.add(p.processId()));
        }
        Set<String> added = new HashSet<>();
        for (final MarketDataSpec.LayerProcess process : MarketDataSpec.processes(next)) {
            if (!before.contains(process.processId())) {
                added.add(process.processId());
            }
        }
        return added;
    }

    /// Stops the layer's processes `previous` has and `next` has not.
    ///
    /// @param previous the current manifest, or `null`
    /// @param next the new manifest
    /// @return how many were stopped
    public int stopRemoved(final @Nullable DeploymentManifest previous, final DeploymentManifest next) {
        if (previous == null) {
            return 0;
        }
        Set<String> kept = new HashSet<>();
        MarketDataSpec.processes(next).forEach(p -> kept.add(p.processId()));
        int stopped = 0;
        for (final MarketDataSpec.LayerProcess process : MarketDataSpec.processes(previous)) {
            if (!kept.contains(process.processId())) {
                try {
                    agent.stopProcess(process.host().id(), process.role());
                    stopped++;
                    LOG.info("Market-data process {} on host {} stopped: the layer no longer has it", process.number(),
                        process.host().id());
                } catch (final AgentClient.AgentCallException e) {
                    LOG.warn("Market-data process {} on host {} not stopped: {}", process.number(),
                        process.host().id(), e.getMessage());
                }
            }
        }
        return stopped;
    }
}
