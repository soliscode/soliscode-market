/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.app.config.FirmsProperties;
import com.soliscode.market.app.config.FixpProperties;
import com.soliscode.market.app.config.SessionsProperties;
import com.soliscode.market.app.config.SessionsProperties.SessionConfig;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.SessionRegistry.SessionInfo;
import com.soliscode.market.session.SessionRegistry.SessionType;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0439 (Feature 042 Rules SET-1, SET-4, SET-5, design §5.3): start-up refuses each binary
/// order-entry setting that cannot work, naming the session.
@Tag("unit")
class FixpSettingsValidatorTest {

    private final List<SessionConfig> list = new ArrayList<>();
    private final List<SessionConfig> firmSessions = new ArrayList<>();
    private final List<SessionInfo> registered = new ArrayList<>();
    private final Map<String, String> dialects = new HashMap<>();
    private final List<Instrument> instruments = new ArrayList<>();
    private final List<String> accounts = new ArrayList<>();
    private final List<MutableOrderContext> orders = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();

    private boolean jdbc;

    private void run(final boolean enabled) {
        FixpProperties fixp = new FixpProperties(enabled, null, null, null, null, null, null, null, null, null, null,
                null);
        new FixpSettingsValidator(fixp, new SessionsProperties(null, null, null, 0, 0, 0, 0, "MARKET", list, null),
                jdbc, new FirmsProperties(List.of(new FirmsProperties.Firm("F", 1, false, firmSessions))), dialects,
                registered, instruments, accounts, orders).validate(errors);
    }

    private static SessionConfig session(final String compId, final @Nullable SessionProtocol protocol) {
        return session(compId, protocol, 0, null, null, null);
    }

    private static SessionConfig session(final String compId, final @Nullable SessionProtocol protocol,
            final int heartbeat, final @Nullable String type, final @Nullable RfqRole role,
            final @Nullable Boolean rfqCod) {
        return new SessionConfig(null, compId, heartbeat, true, null, type, null, null, role, rfqCod, null, protocol);
    }

    private static SessionInfo stored(final String compId, final SessionType type, final RfqRole role,
            final boolean rfqCod, final SessionProtocol protocol) {
        return new SessionInfo("MARKET", compId, 1, type, Set.of(), true, role, rfqCod, protocol);
    }

    private static MutableOrderContext order(final long orderId, final String clOrdId, final @Nullable String account,
            final String compId) {
        OrderContext immutable = new OrderContext(orderId, clOrdId, 1, 7, 0, 0, 0, 1_000_000L, 100L, 0L, 0L, 1, 1,
                0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", account, compId);
    }

    @Test
    @DisplayName("FIX sessions and a FIXP session with only order-entry settings start, enabled or not")
    void validSettings() {
        list.add(session("FIX1", null, 30, "DROP_COPY", RfqRole.DEALER, false));
        dialects.put("FIX1", "fix44-venue");
        run(false);
        assertThat(errors).isEmpty();
        firmSessions.add(session("BIN1", SessionProtocol.FIXP, 0, "ORDER_ENTRY", null, null));
        registered.add(stored("BIN1", SessionType.ORDER_ENTRY, RfqRole.BOTH, true, SessionProtocol.FIXP));
        run(true);
        assertThat(errors).isEmpty();
    }

    @Test
    @DisplayName("SET-1: a FIXP session while binary order entry is off is refused, naming it")
    void fixpSessionWhileDisabled() {
        firmSessions.add(session("BIN1", SessionProtocol.FIXP));
        registered.add(stored("BIN2", SessionType.ORDER_ENTRY, RfqRole.BOTH, true, SessionProtocol.FIXP));
        run(false);
        assertThat(errors).singleElement().asString()
                .contains("session BIN1 (market.firms[0].sessions[0])", "session BIN2 (market_sessions)",
                        "market.order-entry.fixp.enabled is false");
    }

    @Test
    @DisplayName("SET-4: a FIXP session's session-type other than ORDER_ENTRY, rfq-role and "
            + "rfq-cancel-on-disconnect are each refused, naming it")
    void roles() {
        list.add(session("BIN1", SessionProtocol.FIXP, 0, "DROP_COPY", RfqRole.BOTH, true));
        run(true);
        assertThat(errors).hasSize(3).allMatch(e -> e.startsWith("session BIN1 (market.sessions.list[0]) is FIXP"))
                .anyMatch(e -> e.contains("session-type DROP_COPY"))
                .anyMatch(e -> e.contains("rfq-role BOTH"))
                .anyMatch(e -> e.contains("rfq-cancel-on-disconnect"));
    }

    @Test
    @DisplayName("SET-4: a FIXP session from market_sessions is refused for another session type, or an RFQ "
            + "column off its default")
    void storedRoles() {
        registered.add(stored("BIN1", SessionType.RFQ, RfqRole.BOTH, true, SessionProtocol.FIXP));
        registered.add(stored("BIN2", SessionType.ORDER_ENTRY, RfqRole.DEALER, true, SessionProtocol.FIXP));
        registered.add(stored("BIN3", SessionType.ORDER_ENTRY, RfqRole.BOTH, false, SessionProtocol.FIXP));
        registered.add(stored("FIX1", SessionType.RFQ, RfqRole.DEALER, false, SessionProtocol.FIX));
        run(true);
        assertThat(errors).hasSize(3)
                .anyMatch(e -> e.startsWith("session BIN1 (market_sessions)") && e.contains("session_type RFQ"))
                .anyMatch(e -> e.startsWith("session BIN2 (market_sessions)") && e.contains("rfq_role DEALER"))
                .anyMatch(e -> e.startsWith("session BIN3 (market_sessions)")
                        && e.contains("rfq_cancel_on_disconnect false"));
    }

    @Test
    @DisplayName("SET-4: a configured session the registry also holds is checked once, by its settings")
    void configuredAndRegistered() {
        firmSessions.add(session("BIN1", SessionProtocol.FIXP));
        registered.add(stored("BIN1", SessionType.ORDER_ENTRY, RfqRole.BOTH, true, SessionProtocol.FIXP));
        run(true);
        assertThat(errors).isEmpty();
    }

    @Test
    @DisplayName("SET-5: a FIXP session's heartbeat-interval and FIX dialect are refused, naming it")
    void fixSettings() {
        list.add(session("BIN1", SessionProtocol.FIXP, 30, null, null, null));
        dialects.put("BIN1", "fix44-venue");
        registered.add(stored("BIN2", SessionType.ORDER_ENTRY, RfqRole.BOTH, true, SessionProtocol.FIXP));
        dialects.put("BIN2", "fix44-venue");
        run(true);
        assertThat(errors).hasSize(3)
                .anyMatch(e -> e.startsWith("session BIN1 (market.sessions.list[0])")
                        && e.contains("heartbeat-interval 30"))
                .anyMatch(e -> e.startsWith("session BIN1 (market.sessions.list[0])")
                        && e.contains("market.oe-fix.dialects.BIN1"))
                .anyMatch(e -> e.startsWith("session BIN2 (market_sessions)")
                        && e.contains("market.oe-fix.dialects.BIN2"));
    }

    @Test
    @DisplayName("under market.config.source=JDBC, market.sessions.list[] is not read: its FIXP entries are "
            + "neither refused nor shadow the table's")
    void jdbcSourceIgnoresTheList() {
        jdbc = true;
        list.add(session("BIN1", SessionProtocol.FIXP, 30, null, null, null));
        registered.add(stored("BIN1", SessionType.ORDER_ENTRY, RfqRole.DEALER, true, SessionProtocol.FIXP));
        run(true);
        assertThat(errors).singleElement().asString().startsWith("session BIN1 (market_sessions)")
                .contains("rfq_role DEALER");
    }

    @Test
    @DisplayName("SET-1: a FIXP session's client CompID shared with another session, under another acceptor "
            + "CompID, is refused naming both; two FIX sessions may share one, as before")
    void sharedCompId() {
        registered.add(stored("BIN1", SessionType.ORDER_ENTRY, RfqRole.BOTH, true, SessionProtocol.FIXP));
        registered.add(new SessionInfo("OTHER", "BIN1", 1, SessionType.ORDER_ENTRY, Set.of(), true, RfqRole.BOTH, true,
                SessionProtocol.FIX));
        registered.add(stored("FIX1", SessionType.ORDER_ENTRY, RfqRole.BOTH, true, SessionProtocol.FIX));
        registered.add(new SessionInfo("OTHER", "FIX1", 1, SessionType.DROP_COPY, Set.of(), true, RfqRole.BOTH, true,
                SessionProtocol.FIX));
        run(true);
        assertThat(errors).singleElement().asString()
                .contains("client CompID BIN1", "MARKET/BIN1 (FIXP)", "OTHER/BIN1 (FIX)");
    }

    @Test
    @DisplayName("SET-1: one acceptor and client pair declared as FIXP and again (Codex's review) is refused naming "
            + "both declarations, before the registry keeps one; two FIX declarations are left as before")
    void declaredTwice() {
        firmSessions.add(session("BIN1", SessionProtocol.FIXP));
        list.add(session("BIN1", null));
        firmSessions.add(session("FIX1", null));
        list.add(session("FIX1", null));
        run(true);
        assertThat(errors).singleElement().asString()
                .contains("declared 2 times", "market.firms[0].sessions[0] as FIXP", "market.sessions.list[0] as FIX");
    }

    @Test
    @DisplayName("design §5.3: with FIXP enabled, a symbol or account too long for its SBE field is refused")
    void fieldLimits() {
        list.add(session("BIN1", SessionProtocol.FIXP));
        accounts.add("A".repeat(17));
        run(true);
        assertThat(errors).singleElement().asString().contains("account " + "A".repeat(17), "binary order entry");
        errors.clear();
        list.clear();
        run(true);
        assertThat(errors).as("enabled with no FIXP session yet (Codex's review)").singleElement().asString()
                .contains("account " + "A".repeat(17));
        errors.clear();
        run(false);
        assertThat(errors).as("disabled").isEmpty();
    }

    @Test
    @DisplayName("design §5.3: an open order of a FIXP session whose ClOrdID, OrigClOrdID or Account is too long "
            + "is refused, naming the session and the order; one that fits, one closed or a FIX session's is not")
    void openOrders() {
        list.add(session("BIN1", SessionProtocol.FIXP));
        orders.add(order(11, "C".repeat(21), "A".repeat(17), "BIN1"));
        MutableOrderContext renamed = order(12, "NEW", null, "BIN1");
        renamed.updateClOrdId("NEW");
        orders.add(renamed);
        MutableOrderContext replaced = order(13, "OLD-" + "X".repeat(20), null, "BIN1");
        replaced.updateClOrdId("NEW-13");
        orders.add(replaced);
        orders.add(order(14, "C".repeat(20), "A".repeat(16), "BIN1"));
        MutableOrderContext closed = order(15, "C".repeat(30), null, "BIN1");
        closed.setClosedStatus(MutableOrderContext.CLOSED_CANCELLED);
        orders.add(closed);
        orders.add(order(16, "C".repeat(30), null, "FIX1"));
        run(true);
        assertThat(errors).hasSize(2)
                .anyMatch(e -> e.startsWith("session BIN1 (market.sessions.list[0]) is FIXP and has open order 11")
                        && e.contains("ClOrdID (21 characters, over 20)")
                        && e.contains("Account (17 characters, over 16)"))
                .anyMatch(e -> e.contains("open order 13") && e.contains("OrigClOrdID (24 characters, over 20)"));
    }

    @Test
    @DisplayName("design §5.3: an open order's pending request whose ClOrdID is too long is refused")
    void pendingRequest() {
        list.add(session("BIN1", SessionProtocol.FIXP));
        MutableOrderContext order = order(21, "ORD-21", null, "BIN1");
        order.beginRequest(false, "R".repeat(21));
        orders.add(order);
        run(true);
        assertThat(errors).singleElement().asString()
                .contains("open order 21", "the pending request's ClOrdID (21 characters, over 20)");
    }

    @Test
    @DisplayName("built from what the process has: without a session layer only the settings are checked; with "
            + "one, the registry, the instruments, the account names, the dialects and the recovered orders")
    void builtFromWhatTheProcessHas() {
        FixpProperties on = new FixpProperties(true, null, null, null, null, null, null, null, null, null, null,
                null);
        SessionsProperties none = new SessionsProperties(null, null, null, 0, 0, 0, 0, "MARKET", List.of(), null);
        FixpSettingsValidator.of(on, none, false, null, null, null, null, null, null).validate(errors);
        assertThat(errors).isEmpty();

        com.soliscode.market.session.SessionRegistry registry = new com.soliscode.market.session.SessionRegistry();
        registry.register(stored("BIN1", SessionType.ORDER_ENTRY, RfqRole.BOTH, true, SessionProtocol.FIXP));
        com.soliscode.market.api.InstrumentService instrumentService =
                org.mockito.Mockito.mock(com.soliscode.market.api.InstrumentService.class);
        org.mockito.Mockito.when(instrumentService.allInstruments()).thenReturn(List.of());
        com.soliscode.market.api.Account account = org.mockito.Mockito.mock(com.soliscode.market.api.Account.class);
        org.mockito.Mockito.when(account.name()).thenReturn("A".repeat(17));
        com.soliscode.market.api.MembershipService membership =
                org.mockito.Mockito.mock(com.soliscode.market.api.MembershipService.class);
        org.mockito.Mockito.when(membership.allAccounts()).thenReturn(List.of(account));
        com.soliscode.market.session.OrderContextStore store = new com.soliscode.market.session.OrderContextStore();
        store.put(order(31, "C".repeat(21), null, "BIN1"));
        com.soliscode.market.app.config.OeFixProperties oeFix = new com.soliscode.market.app.config.OeFixProperties(
                true, "fix44", Map.of("BIN1", "fix44-venue"), Map.of());
        FixpSettingsValidator.of(on, none, false, null, oeFix, registry, instrumentService, membership, store)
                .validate(errors);
        assertThat(errors).hasSize(3)
                .anyMatch(e -> e.contains("market.oe-fix.dialects.BIN1"))
                .anyMatch(e -> e.contains("account " + "A".repeat(17)))
                .anyMatch(e -> e.contains("open order 31"));
    }
}
