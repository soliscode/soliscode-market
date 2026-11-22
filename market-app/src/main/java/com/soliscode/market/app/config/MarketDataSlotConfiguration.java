/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.marketdata.sbe.ClusterLineChannelBinding;

import io.etcd.jetcd.Client;
import uk.co.real_logic.artio.engine.FixEngine;

/// T-0266 — a market-data process of a scaled-out market-data layer: N active processes, each
/// holding a slot, and spares that take a failed one's slot over. The coordinator binds the slots
/// to processes in etcd; this process follows its own ([MarketDataSlots]) and serves it
/// ([MarketDataSlotControl]): its FIX acceptor bound while it holds a slot, its slot's participants
/// only, its slot's SBE line, and their sessions resumed from their recorded state
/// ([MdSessionStates]) when they come from another process.
///
/// Settings, under `market.market-data.slots`, which the orchestrator gives:
///
/// | Key | Default | |
/// |-----|---------|---|
/// | `process` | (required) | this process's number among the layer's processes |
/// | `etcd-endpoints` | (required) | the orchestrator's etcd |
/// | `key-prefix` | (required) | the layer's records: `<prefix>slots/<slot>`, `<prefix>sessions/<CompID>` |
/// | `outbound-margin` | 100000 | how far above its recorded checkpoint a resumed session's numbers start |
///
/// Each market-data session's slot is its `market-data-slot` in reference data
/// ([MarketDataSlotAssignments]).
@Configuration
@Profile("market-data-primary")
@ConditionalOnProperty(name = "market.market-data.slots.etcd-endpoints")
public class MarketDataSlotConfiguration {

    /// Creates the configuration.
    public MarketDataSlotConfiguration() {
    }

    /// The orchestrator's etcd.
    ///
    /// @param endpoints the endpoints, comma-separated
    /// @return the client
    @Bean(destroyMethod = "close")
    public Client marketDataSlotsEtcd(final @Value("${market.market-data.slots.etcd-endpoints}") String endpoints) {
        return Client.builder().endpoints(endpoints.split(",")).build();
    }

    /// Each market-data session's slot.
    ///
    /// @param firms the firms and their sessions
    /// @param sessions the infrastructure sessions
    /// @return the assignments
    @Bean
    public MarketDataSlotAssignments marketDataSlotAssignments(final ObjectProvider<FirmsProperties> firms,
            final ObjectProvider<SessionsProperties> sessions) {
        return MarketDataSlotAssignments.from(firms.getIfAvailable(), sessions.getIfAvailable());
    }

    /// The participants' recorded sessions, checkpointed from this process's live ones.
    ///
    /// @param etcd the etcd client
    /// @param keyPrefix the layer's records
    /// @param sessions this process's market-data sessions
    /// @return the states, started
    @Bean(destroyMethod = "close")
    public MdSessionStates mdSessionStates(final @Qualifier("marketDataSlotsEtcd") Client etcd,
            final @Value("${market.market-data.slots.key-prefix}") String keyPrefix, final MdArtioSessions sessions) {
        MdSessionStates states = new MdSessionStates(etcd, keyPrefix);
        states.start(sessions::live);
        return states;
    }

    /// What this process does with its slot.
    ///
    /// @param engine the market-data FIX engine
    /// @param lines the SBE feed's live channel, when the process has the SBE feed
    /// @param assignments each session's slot
    /// @param states the recorded sessions
    /// @param outboundMargin `market.market-data.slots.outbound-margin`
    /// @return the control
    @Bean(destroyMethod = "close")
    public MarketDataSlotControl marketDataSlotControl(final @Qualifier("artioFixEngine") FixEngine engine,
            final ObjectProvider<ClusterLineChannelBinding> lines, final MarketDataSlotAssignments assignments,
            final MdSessionStates states,
            final @Value("${market.market-data.slots.outbound-margin:100000}") int outboundMargin) {
        return new MarketDataSlotControl(engine, lines.getIfAvailable(), assignments, states, outboundMargin);
    }

    /// Follows this process's slot.
    ///
    /// @param etcd the etcd client
    /// @param keyPrefix the layer's records
    /// @param process this process's number
    /// @param control serves the slot
    /// @return the follower, started
    @Bean(destroyMethod = "close")
    public MarketDataSlots marketDataSlots(final @Qualifier("marketDataSlotsEtcd") Client etcd,
            final @Value("${market.market-data.slots.key-prefix}") String keyPrefix,
            final @Value("${market.market-data.slots.process}") int process, final MarketDataSlotControl control) {
        MarketDataSlots slots = new MarketDataSlots(etcd, keyPrefix, process);
        slots.start(control::onSlot);
        return slots;
    }
}
