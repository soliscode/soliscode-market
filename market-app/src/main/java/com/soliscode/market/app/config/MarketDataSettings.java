/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.EnumSet;
import java.util.Set;

import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.FieldGroup;

/// T-0423 — what the market-data processes' configurations of Topologies B and C read the same
/// way from `market.market-data.*`: the depth cache seeded from the instruments, and the relay
/// channel's settings for the role that needs them.
final class MarketDataSettings {

    /// The book depth when `market.market-data.depth` is not set.
    static final int DEFAULT_DEPTH = 10;

    private MarketDataSettings() {
    }

    /// A depth cache holding an entry for every instrument, at the configured depth (10 when
    /// unset) with the configured field groups.
    ///
    /// @param marketData market-data properties (depth, field groups)
    /// @param instrumentsProps instrument definitions to register
    /// @return the seeded depth cache store
    static DepthCacheStore seededDepthCache(final MarketDataProperties marketData,
                                            final InstrumentsProperties instrumentsProps) {
        int instrumentCount = instrumentsProps.instruments() != null
                ? instrumentsProps.instruments().size() : 0;
        var store = new DepthCacheStore(instrumentCount);
        Set<FieldGroup> enabledGroups = fieldGroups(marketData);
        int depth = marketData.depth() > 0 ? marketData.depth() : DEFAULT_DEPTH;
        if (instrumentsProps.instruments() != null) {
            for (final var instrument : instrumentsProps.instruments()) {
                store.register(instrument.id(),
                        new DepthCacheEntry(depth, instrument.symbol(), enabledGroups,
                                instrument.referenceOrNone()));
            }
        }
        return store;
    }

    /// The field groups published: the configured ones, always with [FieldGroup#DEPTH].
    ///
    /// @param marketData market-data properties
    /// @return the field groups
    static Set<FieldGroup> fieldGroups(final MarketDataProperties marketData) {
        if (marketData.fields() == null
                || marketData.fields().isEmpty()) {
            return EnumSet.of(FieldGroup.DEPTH);
        }
        Set<FieldGroup> groups = EnumSet.copyOf(marketData.fields());
        groups.add(FieldGroup.DEPTH);
        return groups;
    }

    /// The Chronicle relay channel's settings (Topology B).
    ///
    /// @param md market-data properties
    /// @param role the role that needs them, for the message, e.g. `topology-b-primary`
    /// @return the settings
    /// @throws IllegalStateException if they are missing or the channel's mode is not CHRONICLE
    static MarketDataProperties.RelayChannel.Chronicle requireChronicle(final MarketDataProperties md,
                                                                      final String role) {
        if (md.relayChannel() == null
                || md.relayChannel().chronicle() == null) {
            throw new IllegalStateException(
                    role + " requires market.market-data.relay-channel."
                            + "chronicle.{path,rollCycle,sourceId}");
        }
        if (md.relayChannel().mode()
                != MarketDataProperties.RelayChannel.Mode.CHRONICLE) {
            throw new IllegalStateException(
                    role + " requires relay-channel.mode=CHRONICLE; got "
                            + md.relayChannel().mode());
        }
        return md.relayChannel().chronicle();
    }

    /// The Aeron relay channel's settings (Topology C).
    ///
    /// @param md market-data properties
    /// @param role the role that needs them, for the message, e.g. `topology-c-primary`
    /// @return the settings
    /// @throws IllegalStateException if they are missing or the channel's mode is not AERON
    static MarketDataProperties.RelayChannel.Aeron requireAeron(final MarketDataProperties md, final String role) {
        if (md.relayChannel() == null
                || md.relayChannel().aeron() == null) {
            throw new IllegalStateException(
                    role + " requires market.market-data.relay-channel."
                            + "aeron.{channel,stream-id}");
        }
        if (md.relayChannel().mode()
                != MarketDataProperties.RelayChannel.Mode.AERON) {
            throw new IllegalStateException(
                    role + " requires relay-channel.mode=AERON; got "
                            + md.relayChannel().mode());
        }
        return md.relayChannel().aeron();
    }
}
