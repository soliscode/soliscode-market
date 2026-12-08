/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.agrona.collections.Int2ObjectHashMap;
import org.jspecify.annotations.Nullable;

/// T-0311 (RQ-11, Feature 011 design "Dealer selection"): each requester firm's RFQ dealer
/// relationships, the dealer firms its sessions may ask, from `market.firms[*].rfq-dealer-firms` or,
/// on the JDBC source, the `market_firm_rfq_dealer_firms` table (V14). A firm with none, or an empty
/// list, may ask any dealer; a firm with some may ask only those, never a session with no firm.
///
/// Thread safety: immutable once built; safe to read from any thread.
public final class RfqDealerRelationships {

    /// No firm has relationships.
    public static final RfqDealerRelationships NONE = new RfqDealerRelationships(new Int2ObjectHashMap<>());

    private final Int2ObjectHashMap<int[]> byFirm;

    private RfqDealerRelationships(final Int2ObjectHashMap<int[]> byFirmArg) {
        this.byFirm = byFirmArg;
    }

    /// The relationships the settings give, under their firms' ids. A firm without an explicit id
    /// is given one in order, as the membership bootstrap gives it.
    ///
    /// @param firms the `market.firms` settings, or null
    /// @return the relationships
    public static RfqDealerRelationships fromSettings(final @Nullable FirmsProperties firms) {
        Map<Integer, List<Integer>> lists = new HashMap<>();
        if (firms != null && firms.firms() != null) {
            int nextAutoId = 1;
            for (final FirmsProperties.Firm firm : firms.firms()) {
                if (firm == null || firm.name() == null) {
                    continue;
                }
                int firmId = firm.id() != null ? firm.id() : nextAutoId;
                nextAutoId = Math.max(nextAutoId, firmId + 1);
                if (firm.rfqDealerFirms() != null && !firm.rfqDealerFirms().isEmpty()) {
                    lists.put(firmId, firm.rfqDealerFirms());
                }
            }
        }
        return of(lists);
    }

    /// The relationships in the `market_firm_rfq_dealer_firms` table.
    ///
    /// @param connection a connection to the venue's database
    /// @return the relationships
    /// @throws SQLException if the table cannot be read
    /// @throws IllegalStateException if a row names a dealer firm that is not in `market_firms`, or
    ///     the firm itself
    public static RfqDealerRelationships fromDatabase(final Connection connection) throws SQLException {
        Map<Integer, List<Integer>> lists = new HashMap<>();
        List<String> problems = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT r.firm_id, r.dealer_firm_id, f.firm_id FROM market_firm_rfq_dealer_firms r "
                        + "LEFT JOIN market_firms f ON f.firm_id = r.dealer_firm_id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                int firmId = rs.getInt(1);
                int dealerFirmId = rs.getInt(2);
                rs.getInt(3);
                if (rs.wasNull()) {
                    problems.add("firm " + firmId + " names dealer firm " + dealerFirmId + ", which no firm has");
                } else if (dealerFirmId == firmId) {
                    problems.add("firm " + firmId + " names itself");
                }
                lists.computeIfAbsent(firmId, k -> new ArrayList<>()).add(dealerFirmId);
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("market_firm_rfq_dealer_firms: " + String.join("; ", problems));
        }
        return of(lists);
    }

    private static RfqDealerRelationships of(final Map<Integer, List<Integer>> lists) {
        Int2ObjectHashMap<int[]> byFirm = new Int2ObjectHashMap<>();
        lists.forEach((firm, dealers) -> byFirm.put(firm.intValue(),
                new TreeSet<>(dealers).stream().mapToInt(Integer::intValue).toArray()));
        return new RfqDealerRelationships(byFirm);
    }

    /// Whether the requester firm may ask the dealer firm.
    ///
    /// @param requesterFirmId the requesting session's firm; 0 for none
    /// @param dealerFirmId the dealer's firm; 0 for a session with no firm
    /// @return `true` if it has no relationships, or names the dealer firm
    public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) {
        int[] allowed = requesterFirmId > 0 ? byFirm.get(requesterFirmId) : null;
        return allowed == null || (dealerFirmId > 0 && Arrays.binarySearch(allowed, dealerFirmId) >= 0);
    }

    /// ADR 065 (T-0310, section 3): the dealer firms the requester firm may ask, for its QuoteRequests'
    /// entries.
    ///
    /// @param requesterFirmId the requesting session's firm; 0 for none
    /// @return the dealer firms, sorted (a copy; never empty), or `null` when it may ask any
    public int @Nullable [] allowed(final int requesterFirmId) {
        int[] allowed = requesterFirmId > 0 ? byFirm.get(requesterFirmId) : null;
        return allowed != null ? allowed.clone() : null;
    }

    /// Whether the firm has relationships.
    ///
    /// @param firmId a firm id
    /// @return `true` if it may ask only some dealers
    public boolean has(final int firmId) {
        return byFirm.containsKey(firmId);
    }
}
