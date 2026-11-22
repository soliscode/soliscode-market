/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.marketdata;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/// T-0266 — each market-data participant's slot, as the venue's reference data assigns it: the
/// `market-data-slot` of its session in `market.firms[].sessions[]` or `market.sessions.list[]` of
/// the deployment's config overlay (the venue's `MarketDataSlotAssignments` reads the same
/// entries). The coordinator reads it to refuse a scale-down that would leave a participant
/// without its slot.
public final class MarketDataParticipants {

    private MarketDataParticipants() {
    }

    /// The assigned participants of an overlay, by CompID.
    ///
    /// @param overlay the config overlay
    /// @return each participant's slot; empty if the file cannot be read or assigns none
    public static Map<String, Integer> of(final Path overlay) {
        if (!Files.isReadable(overlay)) {
            return Map.of();
        }
        try (InputStream in = Files.newInputStream(overlay)) {
            Map<String, Integer> slots = new LinkedHashMap<>();
            for (final Object document : new Yaml(new SafeConstructor(new LoaderOptions())).loadAll(in)) {
                Object market = child(document, "market");
                Object firms = child(market, "firms");
                if (firms instanceof List<?> list) {
                    for (final Object firm : list) {
                        add(slots, child(firm, "sessions"));
                    }
                }
                add(slots, child(child(market, "sessions"), "list"));
            }
            return slots;
        } catch (final IOException | RuntimeException e) {
            return Map.of();
        }
    }

    private static void add(final Map<String, Integer> slots, final @Nullable Object sessions) {
        if (!(sessions instanceof List<?> list)) {
            return;
        }
        for (final Object session : list) {
            Object slot = either(session, "market-data-slot", "marketDataSlot");
            Object compId = either(session, "target-comp-id", "targetCompId");
            if (slot instanceof Number number && compId != null) {
                slots.put(compId.toString(), number.intValue());
            }
        }
    }

    private static @Nullable Object either(final @Nullable Object node, final String kebab, final String camel) {
        Object value = child(node, kebab);
        return value != null ? value : child(node, camel);
    }

    private static @Nullable Object child(final @Nullable Object node, final String key) {
        return node instanceof Map<?, ?> map ? map.get(key) : null;
    }
}
