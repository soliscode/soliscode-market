package com.soliscode.market.session;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.InMemoryMembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;

/// Loads firm and session configuration from a JDBC source at startup.
/// Populates the `InMemoryMembershipService` (firms) and `SessionRegistry`
/// (sessions) via bypass-validation apply hooks — seeds are trusted local
/// config, not runtime mutations, so they bypass the admin broadcast channel.
///
/// Thread safety: called from startup thread only; not thread-safe.
public final class FirmConfigLoader {

    private static final Logger log = LoggerFactory.getLogger(FirmConfigLoader.class);

    private final InMemoryMembershipService membershipService;
    private final SessionRegistry sessionRegistry;

    /// Creates a loader wired to the given services.
    ///
    /// @param membershipServiceArg the membership service to seed with firms
    /// @param sessionRegistryArg   the registry to seed with sessions
    public FirmConfigLoader(final InMemoryMembershipService membershipServiceArg,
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
                        "SELECT firm_id, firm_name, smp_enabled FROM market_firms")) {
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
                        rs.getString("firm_name"),
                        rs.getBoolean("smp_enabled"),
                        false,
                        0L, 0L);
                membershipService.applyFirmCreated(firm, Principal.SYSTEM);
                count++;
            }
            log.info("Loaded {} firms from JDBC", count);
        }
    }

    private void loadParticipants(final Connection connection) throws SQLException {
        try (Statement stmt = connection.createStatement();
                ResultSet rs = stmt.executeQuery(
                        "SELECT sender_comp_id, target_comp_id, firm_id, session_type, cancel_on_disconnect "
                                + "FROM market_participants")) {
            int count = 0;
            while (rs.next()) {
                String senderCompId = rs.getString("sender_comp_id");
                String targetCompId = rs.getString("target_comp_id");
                int firmId = rs.getInt("firm_id");
                String sessionTypeName = rs.getString("session_type");
                boolean cancelOnDisconnect = rs.getBoolean("cancel_on_disconnect");

                if (firmId > 0) {
                    // Firm-affiliated sessions route through MembershipService
                    // so the SessionRegistry bridge stays in sync with runtime
                    // session mutations. SessionRegistry is populated via the
                    // onSessionAdded listener wired by MembershipBootstrap.
                    if (membershipService.findSession(senderCompId, targetCompId).isEmpty()) {
                        Session session = new Session(
                                targetCompId, senderCompId, firmId,
                                SessionType.valueOf(sessionTypeName),
                                Set.of(),
                                cancelOnDisconnect,
                                false, 0L, 0L);
                        membershipService.applySessionAdded(session, Principal.SYSTEM);
                    }
                } else {
                    // Infrastructure sessions (firm_id=0) skip MembershipService
                    // and register directly into SessionRegistry — they don't
                    // belong to any firm.
                    SessionRegistry.SessionInfo info = new SessionRegistry.SessionInfo(
                            senderCompId, targetCompId, 0,
                            SessionRegistry.SessionType.valueOf(sessionTypeName),
                            Set.of(),
                            cancelOnDisconnect);
                    sessionRegistry.register(info);
                }
                count++;
            }
            log.info("Loaded {} sessions from JDBC", count);
        }
    }
}
