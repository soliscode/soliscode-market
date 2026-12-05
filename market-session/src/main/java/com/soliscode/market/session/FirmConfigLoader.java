/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipStore;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.api.SessionType;

/// Loads firm and session configuration from a JDBC source at startup.
/// Populates the `MembershipStore` (firms) and `SessionRegistry`
/// (sessions) via bypass-validation apply hooks — seeds are trusted local
/// config, not runtime mutations, so they bypass the admin broadcast channel.
///
/// Thread safety: called from startup thread only; not thread-safe.
public final class FirmConfigLoader {

    private static final Logger LOG = LoggerFactory.getLogger(FirmConfigLoader.class);

    private final MembershipStore membershipService;
    private final SessionRegistry sessionRegistry;

    /// Creates a loader wired to the given services.
    ///
    /// @param membershipServiceArg the membership service to seed with firms
    /// @param sessionRegistryArg   the registry to seed with sessions
    public FirmConfigLoader(final MembershipStore membershipServiceArg,
                            final SessionRegistry sessionRegistryArg) {
        this.membershipService = membershipServiceArg;
        this.sessionRegistry = sessionRegistryArg;
    }

    /// Loads configuration from the given JDBC connection.
    /// Called once at startup before the FIX acceptor opens.
    ///
    /// @param connection an open JDBC connection; caller closes it
    /// @throws SQLException if a database access error occurs
    public void loadFromJdbc(final Connection connection) throws SQLException {
        loadFirms(connection);
        // T-0522 (ADR 057, section 5): every client CompID's gateway, from the sessions seeded before and
        // the removed rows, read once, before the live rows are checked against it.
        Map<String, Integer> gateways = new HashMap<>();
        for (final Session seeded : membershipService.allSessions()) {
            gateways.putIfAbsent(seeded.targetCompId(), seeded.gateway());
        }
        loadRemovedGateways(connection, gateways);
        loadParticipants(connection, gateways);
    }

    private void loadFirms(final Connection connection) throws SQLException {
        try (Statement stmt = connection.createStatement();
                ResultSet rs = stmt.executeQuery(
                        "SELECT firm_id, name, smp_enabled, suspended, created_at_nanos, updated_at_nanos "
                                + "FROM market_firms")) {
            int count = 0;
            while (rs.next()) {
                int firmId = rs.getInt("firm_id");
                // Skip if already seeded by YAML/runtime (JDBC is an optional
                // secondary source; first-write wins).
                if (membershipService.findFirm(firmId).isPresent()) {
                    continue;
                }
                Firm firm = new Firm(
                        firmId,
                        rs.getString("name"),
                        rs.getBoolean("smp_enabled"),
                        rs.getBoolean("suspended"),
                        rs.getLong("created_at_nanos"), rs.getLong("updated_at_nanos"));
                membershipService.applyFirmCreated(firm, Principal.SYSTEM);
                count++;
            }
            LOG.info("Loaded {} firms from JDBC", count);
        }
    }

    /// T-0296: the sessions `MembershipJdbcDualWriter` writes to `market_sessions` (it read a
    /// `market_participants` table, which no migration creates, and firms by a `firm_name`
    /// column, which `market_firms` does not have). Removed sessions are not loaded.
    /// T-0522 (ADR 057, section 5): the gateways of removed sessions (their rows are kept), so that a
    /// client CompID cannot come back on another gateway.
    private void loadRemovedGateways(final Connection connection, final Map<String, Integer> gateways)
            throws SQLException {
        try (Statement stmt = connection.createStatement();
                ResultSet rs = stmt.executeQuery("SELECT target_comp_id, gateway FROM market_sessions WHERE removed")) {
            while (rs.next()) {
                // A removed row keeps its gateway, even one past the venue's count today.
                String clientCompId = rs.getString("target_comp_id");
                int gateway = rs.getInt("gateway");
                membershipService.noteRemovedGateway(clientCompId, gateway);
                gateways.putIfAbsent(clientCompId, gateway);
            }
        }
    }

    /// T-0522 (ADR 057, section 5): a stored session's gateway, refused at start-up when it is not one of
    /// the venue's or when another session of the same client CompID names another gateway (in the table
    /// or in the configuration loaded before it).
    private int gateway(final int stored, final String clientCompId, final Map<String, Integer> gateways) {
        int gateway = stored;
        if (gateway < 1 || gateway > membershipService.gatewayCount()) {
            throw new IllegalStateException("market_sessions: session " + clientCompId + " names gateway " + gateway
                    + "; the venue has gateways 1 to " + membershipService.gatewayCount()
                    + " (market.session.gateways)");
        }
        Integer other = gateways.putIfAbsent(clientCompId, gateway);
        if (other != null && other != gateway) {
            throw new IllegalStateException("market_sessions: client CompID " + clientCompId + " is on gateways "
                    + other + " and " + gateway + "; a client CompID has one gateway (ADR 057)");
        }
        return gateway;
    }

    private void loadParticipants(final Connection connection, final Map<String, Integer> gateways)
            throws SQLException {
        try (Statement stmt = connection.createStatement();
                ResultSet rs = stmt.executeQuery(
                        "SELECT sender_comp_id, target_comp_id, firm_id, session_type, allowed_instrument_ids, "
                                + "cancel_on_disconnect, created_at_nanos, updated_at_nanos, rfq_role, "
                                + "rfq_cancel_on_disconnect, protocol, gateway "
                                + "FROM market_sessions WHERE NOT removed")) {
            int count = 0;
            while (rs.next()) {
                String senderCompId = rs.getString("sender_comp_id");
                String targetCompId = rs.getString("target_comp_id");
                int firmId = rs.getInt("firm_id");
                String sessionTypeName = rs.getString("session_type");
                boolean cancelOnDisconnect = rs.getBoolean("cancel_on_disconnect");
                Set<Integer> allowed = instrumentIds(rs.getString("allowed_instrument_ids"));
                // T-0301 (V11): the session's RFQ role; absent or unknown reads as BOTH.
                RfqRole rfqRole = rfqRole(rs.getString("rfq_role"));
                // T-0303 (V12): whether its RFQ quotes are withdrawn when it disconnects.
                boolean rfqCancelOnDisconnect = rs.getBoolean("rfq_cancel_on_disconnect");
                // T-0439 (V22, Feature 042 Rule SET-1): FIX or FIXP; anything else refuses start-up.
                SessionProtocol protocol = protocol(rs.getString("protocol"), targetCompId);
                int gateway = gateway(rs.getInt("gateway"), targetCompId, gateways);

                if (firmId > 0) {
                    // Firm-affiliated sessions route through MembershipService
                    // so the SessionRegistry bridge stays in sync with runtime
                    // session mutations. SessionRegistry is populated via the
                    // onSessionAdded listener wired by MembershipBootstrap.
                    Optional<Session> seeded = membershipService.findSession(senderCompId, targetCompId);
                    seeded.ifPresent(other -> refuseProtocolConflict(other, protocol, "market_sessions"));
                    if (seeded.isEmpty()) {
                        Session session = new Session(
                                targetCompId, senderCompId, firmId,
                                SessionType.valueOf(sessionTypeName),
                                allowed,
                                cancelOnDisconnect,
                                false, rs.getLong("created_at_nanos"), rs.getLong("updated_at_nanos"), rfqRole,
                                rfqCancelOnDisconnect, protocol, gateway); // T-0522 (V23)
                        membershipService.applySessionAdded(session, Principal.SYSTEM);
                    }
                } else {
                    // Infrastructure sessions (firm_id=0) skip MembershipService
                    // and register directly into SessionRegistry — they don't
                    // belong to any firm.
                    SessionRegistry.SessionInfo info = new SessionRegistry.SessionInfo(
                            senderCompId, targetCompId, 0,
                            SessionRegistry.SessionType.valueOf(sessionTypeName),
                            allowed,
                            cancelOnDisconnect,
                            rfqRole,
                            rfqCancelOnDisconnect,
                            protocol,
                            gateway); // T-0522: an infrastructure session has its gateway too
                    sessionRegistry.register(info);
                }
                count++;
            }
            LOG.info("Loaded {} sessions from JDBC", count);
        }
    }

    /// The ids in a comma-separated list, as `MembershipJdbcDualWriter` writes them; empty for
    /// none (every instrument).
    ///
    /// @param csv the list, or `null`
    /// @return the ids
    static Set<Integer> instrumentIds(final @Nullable String csv) {
        if (csv == null || csv.isBlank()) {
            return Set.of();
        }
        Set<Integer> ids = new HashSet<>();
        for (final String id : csv.split(",", -1)) {
            if (!id.isBlank()) {
                ids.add(Integer.parseInt(id.trim()));
            }
        }
        return Set.copyOf(ids);
    }

    /// T-0439 (Feature 042 Rule SET-1): the first seeding of a session wins (the firms' YAML or
    /// `market_sessions`, whichever is loaded first); a second declaration of it whose protocol
    /// differs, FIXP on either side, refuses start-up instead of being dropped.
    ///
    /// @param seeded the session already seeded
    /// @param protocol the second declaration's protocol
    /// @param where where the second declaration is
    /// @throws IllegalStateException if the protocols differ and one is FIXP
    public static void refuseProtocolConflict(final Session seeded, final SessionProtocol protocol,
            final String where) {
        if (seeded.protocol() != protocol
                && (seeded.protocol() == SessionProtocol.FIXP || protocol == SessionProtocol.FIXP)) {
            throw new IllegalStateException("session " + seeded.senderCompId() + "/" + seeded.targetCompId()
                    + " is declared " + seeded.protocol() + " and, in " + where + ", " + protocol
                    + "; declare it once, with one protocol (Feature 042 SET-1)");
        }
    }

    /// T-0439: a session's protocol, `FIX` when the column is empty.
    ///
    /// @param name the column's value, or `null`
    /// @param targetCompId the session's client CompID, for the message
    /// @return the protocol
    /// @throws IllegalStateException if it names neither FIX nor FIXP
    static SessionProtocol protocol(final @Nullable String name, final String targetCompId) {
        if (name == null || name.isBlank()) {
            return SessionProtocol.FIX;
        }
        try {
            return SessionProtocol.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            throw new IllegalStateException("market_sessions: session " + targetCompId + " has protocol '" + name
                    + "'; it must be FIX or FIXP", e);
        }
    }

    private static RfqRole rfqRole(final @Nullable String name) {
        if (name == null) {
            return RfqRole.BOTH;
        }
        try {
            return RfqRole.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            LOG.warn("Unknown rfq_role '{}' in market_sessions; using BOTH", name);
            return RfqRole.BOTH;
        }
    }
}
