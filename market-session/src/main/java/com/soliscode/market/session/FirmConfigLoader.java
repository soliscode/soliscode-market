package com.soliscode.market.session;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipStore;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.Session;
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
        loadParticipants(connection);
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
    private void loadParticipants(final Connection connection) throws SQLException {
        try (Statement stmt = connection.createStatement();
                ResultSet rs = stmt.executeQuery(
                        "SELECT sender_comp_id, target_comp_id, firm_id, session_type, allowed_instrument_ids, "
                                + "cancel_on_disconnect, created_at_nanos, updated_at_nanos, rfq_role, "
                                + "rfq_cancel_on_disconnect "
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

                if (firmId > 0) {
                    // Firm-affiliated sessions route through MembershipService
                    // so the SessionRegistry bridge stays in sync with runtime
                    // session mutations. SessionRegistry is populated via the
                    // onSessionAdded listener wired by MembershipBootstrap.
                    if (membershipService.findSession(senderCompId, targetCompId).isEmpty()) {
                        Session session = new Session(
                                targetCompId, senderCompId, firmId,
                                SessionType.valueOf(sessionTypeName),
                                allowed,
                                cancelOnDisconnect,
                                false, rs.getLong("created_at_nanos"), rs.getLong("updated_at_nanos"), rfqRole,
                                rfqCancelOnDisconnect);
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
                            rfqCancelOnDisconnect);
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
