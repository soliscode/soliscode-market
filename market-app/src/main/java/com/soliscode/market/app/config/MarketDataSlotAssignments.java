/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

/// T-0266 — the slot of the market-data layer that serves each market-data session, from its
/// entry in `market.firms[].sessions[]` or `market.sessions.list[]` (`market-data-slot`), by the
/// client's CompID. A session with none is served by no slot.
public final class MarketDataSlotAssignments {

    private final Map<String, Integer> slotByCompId;

    private MarketDataSlotAssignments(final Map<String, Integer> slotByCompIdArg) {
        this.slotByCompId = Map.copyOf(slotByCompIdArg);
    }

    /// Reads the sessions' assignments.
    ///
    /// @param firms the firms and their sessions, or `null`
    /// @param sessions the infrastructure sessions, or `null`
    /// @return the assignments
    /// @throws IllegalStateException if a slot is negative
    public static MarketDataSlotAssignments from(final @Nullable FirmsProperties firms,
            final @Nullable SessionsProperties sessions) {
        Map<String, Integer> byCompId = new HashMap<>();
        if (firms != null && firms.firms() != null) {
            for (final FirmsProperties.Firm firm : firms.firms()) {
                add(byCompId, firm.sessions(), "market.firms[" + firm.name() + "].sessions");
            }
        }
        if (sessions != null) {
            add(byCompId, sessions.list(), "market.sessions.list");
        }
        return new MarketDataSlotAssignments(byCompId);
    }

    private static void add(final Map<String, Integer> byCompId,
            final @Nullable List<SessionsProperties.SessionConfig> configs, final String where) {
        if (configs == null) {
            return;
        }
        for (final SessionsProperties.SessionConfig config : configs) {
            Integer slot = config.marketDataSlot();
            if (slot == null) {
                continue;
            }
            if (slot < 0) {
                throw new IllegalStateException(where + "[" + config.targetCompId() + "].market-data-slot: " + slot
                        + " is negative");
            }
            byCompId.put(config.targetCompId(), slot);
        }
    }

    /// The slot that serves a session.
    ///
    /// @param compId the client's CompID
    /// @return the slot, or -1 if none is assigned
    public int slotOf(final String compId) {
        Integer slot = slotByCompId.get(compId);
        return slot == null ? -1 : slot;
    }

    /// Every assignment, by CompID.
    ///
    /// @return the assignments
    public Map<String, Integer> all() {
        return slotByCompId;
    }
}
