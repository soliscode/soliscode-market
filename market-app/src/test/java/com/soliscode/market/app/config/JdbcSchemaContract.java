/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionRecords;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.Validator;
import com.soliscode.market.app.instrument.InstrumentGroupJdbcDualWriter;
import com.soliscode.market.app.instrument.InstrumentJdbcStore;
import com.soliscode.market.app.membership.MembershipJdbcDualWriter;
import com.soliscode.market.audit.BestExecutionRecord;
import com.soliscode.market.audit.JdbcAuditStore;
import com.soliscode.market.audit.JdbcBestExecutionRecords;
import com.soliscode.market.audit.TradeRecord;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.refdata.InMemorySystemConfigService;
import com.soliscode.market.session.DealerListLoader;
import com.soliscode.market.session.FirmConfigLoader;
import com.soliscode.market.session.JdbcReferencePriceStore;
import com.soliscode.market.session.LastTradePriceCache;
import com.soliscode.market.session.SessionRegistry;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0296: the venue's JDBC schema contract, run on each database it supports.
///
/// The Flyway migrations build the schema from an empty database, and every JDBC writer then
/// writes, and rewrites, its rows: config, membership (firms, accounts, sessions), instrument
/// groups, reference prices and the audit trade records and watermark. Each test starts from an
/// empty database ([#emptyDatabase]).
abstract class JdbcSchemaContract {

    private static final Principal OPERATOR =
            new Principal("alice", Set.of("VENUE_OPERATOR", "RISK_ADMIN"), "test:jdbc-contract");

    private static final ConfigKey<Long> KEY = new ConfigKey<>("test.risk.max-order-notional", Long.class,
            1_000_000L, Mutability.LIVE, TakesEffect.PER_ORDER, ConfigRole.VENUE_OPERATOR, Validator.alwaysValid());

    private DataSource ds;

    /// An empty database.
    ///
    /// @return its data source
    /// @throws Exception if it cannot be prepared
    protected abstract DataSource emptyDatabase() throws Exception;

    @BeforeEach
    void migrate() throws Exception {
        ds = emptyDatabase();
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
    }

    @Test
    @DisplayName("the migrations build the schema from an empty database")
    void theMigrationsBuildTheSchemaFromAnEmptyDatabase() throws Exception {
        assertThat(Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().info().current()
                .getVersion().getVersion()).isEqualTo("25");
        assertThat(count("SELECT COUNT(*) FROM market_price_scale WHERE decimals = 9")).isEqualTo(1);
        for (final String table : List.of("market_config_properties", "market_instruments", "market_reference_prices",
                "market_firm_config", "market_config_audit", "market_firms", "market_accounts", "market_sessions",
                "market_instrument_groups", "market_trade_records", "audit_watermarks", "rfq_dealer_allowlist",
                "market_rfq_best_execution", "audit_output_places")) {
            assertThat(count("SELECT COUNT(*) FROM " + table)).as(table).isZero();
        }
    }

    /// A database migrated before T-0296 stopped at V5: V6 failed on it. It now migrates to the
    /// latest, with V1's unused session tables replaced.
    @Test
    @DisplayName("a database that stopped at V5 migrates to the latest")
    void aDatabaseThatStoppedAtV5MigratesToTheLatest() throws Exception {
        DataSource stopped = emptyDatabase();
        Flyway.configure().dataSource(stopped).locations("classpath:db/migration").target("5").load().migrate();
        Flyway latest = Flyway.configure().dataSource(stopped).locations("classpath:db/migration").load();
        assertThat(latest.migrate().success).isTrue();
        assertThat(latest.info().current().getVersion().getVersion()).isEqualTo("25");
        ds = stopped;
        assertThat(count("SELECT COUNT(*) FROM market_sessions")).isZero();
    }

    @Test
    @DisplayName("the membership writer writes and rewrites firms accounts and sessions")
    void theMembershipWriterWritesAndRewritesFirmsAccountsAndSessions() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        try (MembershipJdbcDualWriter writer = new MembershipJdbcDualWriter(ds, Runnable::run, false)) {
            writer.register(svc);
            svc.createFirm(new NewFirmRequest(1, "Alpha", true), OPERATOR, "onboard").get();
            svc.suspendFirm(1, OPERATOR, "compliance").get();
            svc.createAccount(new NewAccountRequest(10, 1, "BOOK-A", 5_000_000L, 0, 0, 0, 0, 0, 0),
                    OPERATOR, "onboard").get();
            svc.closeAccount(10, OPERATOR, "closed").get();
            svc.addSession(new NewSessionRequest("CLIENT-1", "MARKET", 1, SessionType.ORDER_ENTRY, Set.of(3, 1),
                    true), OPERATOR, "onboard").get();
            // NewSessionRequest names the target CompID first: this session's sender is MARKET.
            svc.removeSession("MARKET", "CLIENT-1", OPERATOR, "offboard").get();
        }
        assertThat(text("SELECT name FROM market_firms WHERE firm_id = 1 AND suspended")).isEqualTo("Alpha");
        assertThat(count("SELECT COUNT(*) FROM market_accounts WHERE account_id = 10 AND closed"
                + " AND max_order_notional = 5000000")).isEqualTo(1);
        assertThat(text("SELECT allowed_instrument_ids FROM market_sessions WHERE sender_comp_id = 'MARKET'"
                + " AND target_comp_id = 'CLIENT-1' AND removed AND cancel_on_disconnect")).isEqualTo("1,3");
    }

    /// The firms and sessions written to the database are what a venue on the JDBC source loads
    /// at its next start (`FirmConfigLoader`); a removed session is not loaded.
    @Test
    @DisplayName("firms and sessions written are loaded at the next start")
    void firmsAndSessionsWrittenAreLoadedAtTheNextStart() throws Exception {
        InMemoryMembershipService before = new InMemoryMembershipService();
        try (MembershipJdbcDualWriter writer = new MembershipJdbcDualWriter(ds, Runnable::run, false)) {
            writer.register(before);
            before.createFirm(new NewFirmRequest(2, "Bravo", false), OPERATOR, "onboard").get();
            before.addSession(new NewSessionRequest("CLIENT-2", "MARKET", 2, SessionType.ORDER_ENTRY, Set.of(5),
                    false, RfqRole.DEALER, false), OPERATOR, "onboard").get();
            before.addSession(new NewSessionRequest("CLIENT-3", "MARKET", 2, SessionType.ORDER_ENTRY, Set.of(),
                    false), OPERATOR, "onboard").get();
            before.removeSession("MARKET", "CLIENT-3", OPERATOR, "offboard").get();
        }

        InMemoryMembershipService after = new InMemoryMembershipService();
        try (Connection conn = ds.getConnection()) {
            new FirmConfigLoader(after, new SessionRegistry()).loadFromJdbc(conn);
        }
        assertThat(after.findFirm(2)).hasValueSatisfying(f -> assertThat(f.name()).isEqualTo("Bravo"));
        assertThat(after.findSession("MARKET", "CLIENT-2"))
                .hasValueSatisfying(s -> {
                    assertThat(s.allowedInstrumentIds()).containsExactly(5);
                    assertThat(s.rfqRole()).as("T-0301: the RFQ role (V11)").isEqualTo(RfqRole.DEALER);
                    assertThat(s.rfqCancelOnDisconnect()).as("T-0303: V12").isFalse();
                });
        assertThat(after.findSession("MARKET", "CLIENT-3")).as("removed").isEmpty();
    }

    /// T-0522 (V23, ADR 057 section 5): a session's gateway is written and loaded, and a removed
    /// session's row keeps it, so that its client CompID cannot come back on another gateway.
    @Test
    @DisplayName("a session's gateway is written and loaded, and a removed one's is kept")
    void aSessionsGatewayIsWrittenAndKept() throws Exception {
        InMemoryMembershipService before = new InMemoryMembershipService();
        before.setGatewayCount(2);
        try (MembershipJdbcDualWriter writer = new MembershipJdbcDualWriter(ds, Runnable::run, false)) {
            writer.register(before);
            before.createFirm(new NewFirmRequest(5, "Echo", false), OPERATOR, "onboard").get();
            before.addSession(new NewSessionRequest("GW-2", "MARKET", 5, SessionType.ORDER_ENTRY, Set.of(), true,
                    RfqRole.BOTH, true, 2), OPERATOR, "onboard").get();
            before.addSession(new NewSessionRequest("GONE", "MARKET", 5, SessionType.ORDER_ENTRY, Set.of(), true,
                    RfqRole.BOTH, true, 2), OPERATOR, "onboard").get();
            before.removeSession("MARKET", "GONE", OPERATOR, "off").get();
        }
        assertThat(text("SELECT gateway FROM market_sessions WHERE target_comp_id = 'GW-2'")).isEqualTo("2");

        InMemoryMembershipService after = new InMemoryMembershipService();
        after.setGatewayCount(2);
        try (Connection conn = ds.getConnection()) {
            new FirmConfigLoader(after, new SessionRegistry()).loadFromJdbc(conn);
        }
        assertThat(after.findSession("MARKET", "GW-2")).map(Session::gateway).contains(2);
        assertThat(after.validateAddSession(new NewSessionRequest("GONE", "MARKET", 5, SessionType.ORDER_ENTRY,
                Set.of(), true), OPERATOR, "back")).as("a removed CompID stays on its gateway")
                .hasMessageContaining("is gateway 2's");

        // An infrastructure session (firm 0) keeps its gateway too; a gateway the venue lacks, or a client
        // CompID on two gateways, refuses the start.
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("INSERT INTO market_sessions (sender_comp_id, target_comp_id, firm_id, session_type, "
                    + "cancel_on_disconnect, created_at_nanos, updated_at_nanos, gateway) "
                    + "VALUES ('MARKET', 'INFRA-2', 0, 'ORDER_ENTRY', TRUE, 0, 0, 2)");
        }
        SessionRegistry registry = new SessionRegistry();
        InMemoryMembershipService again = new InMemoryMembershipService();
        again.setGatewayCount(2);
        try (Connection conn = ds.getConnection()) {
            new FirmConfigLoader(again, registry).loadFromJdbc(conn);
        }
        assertThat(registry.findByTargetCompId("INFRA-2")).isNotNull()
                .extracting(SessionRegistry.SessionInfo::gateway).isEqualTo(2);
        InMemoryMembershipService one = new InMemoryMembershipService();
        try (Connection conn = ds.getConnection()) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> new FirmConfigLoader(one, new SessionRegistry())
                    .loadFromJdbc(conn)).hasMessageContaining("names gateway 2; the venue has gateways 1 to 1");
        }
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("INSERT INTO market_sessions (sender_comp_id, target_comp_id, firm_id, session_type, "
                    + "cancel_on_disconnect, created_at_nanos, updated_at_nanos, gateway) "
                    + "VALUES ('OTHER', 'GW-2', 5, 'ORDER_ENTRY', TRUE, 0, 0, 1)");
        }
        InMemoryMembershipService split = new InMemoryMembershipService();
        split.setGatewayCount(2);
        try (Connection conn = ds.getConnection()) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> new FirmConfigLoader(split, new SessionRegistry())
                    .loadFromJdbc(conn)).hasMessageContaining("client CompID GW-2 is on gateways");
        }
    }

    /// T-0439 (V22, Feature 042 Rule SET-1): a session is written FIX, the default, and one the
    /// operator makes FIXP in the table is loaded as FIXP, into the membership and the registry.
    @Test
    @DisplayName("a session's protocol is written FIX and loaded as the table holds it")
    void aSessionsProtocolIsLoadedAsTheTableHoldsIt() throws Exception {
        InMemoryMembershipService before = new InMemoryMembershipService();
        try (MembershipJdbcDualWriter writer = new MembershipJdbcDualWriter(ds, Runnable::run, false)) {
            writer.register(before);
            before.createFirm(new NewFirmRequest(4, "Delta", false), OPERATOR, "onboard").get();
            before.addSession(new NewSessionRequest("BIN-4", "MARKET", 4, SessionType.ORDER_ENTRY, Set.of(),
                    true), OPERATOR, "onboard").get();
            before.addSession(new NewSessionRequest("FIX-4", "MARKET", 4, SessionType.ORDER_ENTRY, Set.of(),
                    true), OPERATOR, "onboard").get();
        }
        assertThat(text("SELECT protocol FROM market_sessions WHERE target_comp_id = 'BIN-4'")).isEqualTo("FIX");
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("UPDATE market_sessions SET protocol = 'FIXP' WHERE target_comp_id = 'BIN-4'");
            st.execute("INSERT INTO market_sessions (sender_comp_id, target_comp_id, firm_id, session_type, "
                    + "cancel_on_disconnect, created_at_nanos, updated_at_nanos, protocol) "
                    + "VALUES ('MARKET', 'INFRA-BIN', 0, 'ORDER_ENTRY', TRUE, 0, 0, 'FIXP')");
        }

        InMemoryMembershipService after = new InMemoryMembershipService();
        SessionRegistry registry = new SessionRegistry();
        try (Connection conn = ds.getConnection()) {
            new FirmConfigLoader(after, registry).loadFromJdbc(conn);
        }
        assertThat(after.findSession("MARKET", "BIN-4"))
                .hasValueSatisfying(s -> assertThat(s.protocol()).isEqualTo(SessionProtocol.FIXP));
        assertThat(after.findSession("MARKET", "FIX-4"))
                .hasValueSatisfying(s -> assertThat(s.protocol()).isEqualTo(SessionProtocol.FIX));
        assertThat(registry.findByTargetCompId("INFRA-BIN"))
                .satisfies(i -> assertThat(i).isNotNull().extracting(SessionRegistry.SessionInfo::protocol)
                        .isEqualTo(SessionProtocol.FIXP));
    }

    /// The RFQ dealer allowlist an operator fills is what a venue on the JDBC source loads.
    @Test
    @DisplayName("the dealer allowlist is loaded at start")
    void theDealerAllowlistIsLoadedAtStart() throws Exception {
        SessionRegistry registry = new SessionRegistry();
        registry.register(new SessionRegistry.SessionInfo("MARKET", "DEALER1", 3,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), false));
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("INSERT INTO rfq_dealer_allowlist (instrument_id, dealer_comp_id) VALUES (2, 'DEALER1')");
        }
        DealerListLoader loader = new DealerListLoader(registry);
        try (Connection conn = ds.getConnection()) {
            loader.loadFromJdbc(conn);
        }
        assertThat(loader.buildInstrumentDealerMap()).containsOnlyKeys(2);
        assertThat(loader.buildInstrumentDealerMap().get(2)).containsExactly("DEALER1");
    }

    /// Feature 041 RD-8: an instrument edited at runtime has its edit after a restart; its halted
    /// state does not survive.
    @Test
    @DisplayName("an instrument edited at runtime keeps its edit after a restart")
    void anInstrumentEditedAtRuntimeKeepsItsEditAfterARestart() throws Exception {
        ObjectMapper mapper = JsonMapper.builder().build();
        InMemoryInstrumentService before = seededFromSettings();
        try (InstrumentJdbcStore store = new InstrumentJdbcStore(ds, mapper, Runnable::run, false)) {
            store.loadInto(before);
            assertThat(count("SELECT COUNT(*) FROM market_instruments")).as("filled from the settings").isEqualTo(1);
            store.register(before);
            InstrumentReference ust = new InstrumentReference("TNOTE", "91282CJL6", SecurityIdSource.CUSIP,
                    new BigDecimal("4.5"), LocalDate.of(2033, 11, 15), LocalDate.of(2023, 11, 15), "USD");
            before.updateInstrument(1, new InstrumentUpdate(3_906_250L, null, null, null, null, null, null, null,
                    null, null, null, null, null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                    FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                    FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(ust)),
                    OPERATOR, "1/256 and its CUSIP").get();
            before.haltInstrument(1, OPERATOR, "halt").get();
        }
        assertThat(text("SELECT security_id FROM market_instruments WHERE id = 1")).isEqualTo("91282CJL6");

        InMemoryInstrumentService after = seededFromSettings();
        try (InstrumentJdbcStore store = new InstrumentJdbcStore(ds, mapper, Runnable::run, false)) {
            store.loadInto(after);
        }
        Instrument restarted = after.findInstrument(1).orElseThrow();
        assertThat(restarted.tickSize()).isEqualTo(3_906_250L);
        assertThat(restarted.reference().securityId()).isEqualTo("91282CJL6");
        assertThat(restarted.reference().couponRate()).isEqualByComparingTo("4.5");
        assertThat(restarted.halted()).as("trading state is not restored").isFalse();
        assertThat(after.findInstrumentBySecurityId(SecurityIdSource.CUSIP, "91282CJL6")).isPresent();
    }

    /// One instrument, as the settings would seed it.
    private static InMemoryInstrumentService seededFromSettings() {
        InMemoryInstrumentService svc = new InMemoryInstrumentService();
        svc.applyInstrumentCreated(new Instrument(1, "UST10Y", PriceScale.UNIT, 0L, 0L, 1L, 0L, TradingMode.ORDER,
                1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L), Principal.SYSTEM);
        return svc;
    }

    @Test
    @DisplayName("the group writer writes and rewrites a group with nulls")
    void theGroupWriterWritesAndRewritesAGroupWithNulls() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        try (InstrumentGroupJdbcDualWriter writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false)) {
            writer.register(svc);
            svc.createGroup(new NewGroupRequest("UST", "Treasuries", null, Duration.ofSeconds(30), Set.of("D1"),
                    null, new RiskLimitsConfig(1_000_000L, null, null), Set.of(TradingMode.ORDER)),
                    OPERATOR, "create").get();
            svc.updateGroup("UST", new GroupUpdate("US Treasuries", FieldOverride.keep(),
                    FieldOverride.set(Duration.ofSeconds(45)), FieldOverride.keep(), FieldOverride.keep(),
                    FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                    FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                    FieldOverride.set(5), FieldOverride.set(RfqDisclosure.POST_TRADE), FieldOverride.keep(),
                    FieldOverride.set(RfqDealerFeedback.COVER), FieldOverride.set(Boolean.FALSE),
                    FieldOverride.set(250L), FieldOverride.set(RfqQuoteLife.END_AT_CLOSE)),
                    OPERATOR, "rename").get();
        }
        assertThat(count("SELECT COUNT(*) FROM market_instrument_groups WHERE group_id = 'UST'"
                + " AND name = 'US Treasuries' AND rfq_quote_window_seconds = 45 AND trading_schedule_json IS NULL"
                + " AND risk_max_daily_notional IS NULL AND risk_max_order_notional = 1000000"
                // T-0311 (V13): the dealers-per-request bounds, NULL for none.
                + " AND rfq_dealers_per_request_min IS NULL AND rfq_dealers_per_request_max = 5"
                // T-0313 (V17): the disclosure model and anonymous minimum, NULL for none.
                + " AND rfq_anonymization_strategy = 'POST_TRADE' AND rfq_anonymization_min_dealers IS NULL"
                // T-0314 (V18): the dealer-feedback level.
                + " AND rfq_dealer_feedback = 'COVER'"
                // T-0312 (V19): the size disclosure.
                + " AND rfq_show_size_to_dealers = FALSE"
                // T-0358 (V20): the minimum quote size.
                + " AND rfq_min_quote_size = 250"
                // T-0361 (V21): the quote life.
                + " AND rfq_quote_life = 'END_AT_CLOSE'"))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the config writer writes and rewrites a key")
    void theConfigWriterWritesAndRewritesAKey() throws Exception {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        try (ConfigJdbcDualWriter writer = new ConfigJdbcDualWriter(ds, Runnable::run, false)) {
            writer.register(svc, new OneKey(KEY));
            svc.set(KEY, 5L, OPERATOR, "first").get();
            svc.set(KEY, 6L, OPERATOR, "second").get();
        }
        assertThat(text("SELECT value FROM market_config_properties WHERE key = '" + KEY.name() + "'"))
                .isEqualTo("6");
    }

    @Test
    @DisplayName("the reference price store writes rewrites and reads prices of instruments not in the table")
    void theReferencePriceStoreWritesRewritesAndReadsPricesOfInstrumentsNotInTheTable() throws Exception {
        JdbcReferencePriceStore store = new JdbcReferencePriceStore(ds);
        store.persistEntry(7, 99_515_625_000L, 0L, 0);
        store.persistEntry(7, 99_503_906_250L, 100_000_000_000L, 1);
        LastTradePriceCache cache = new LastTradePriceCache(16);
        store.loadInto(cache);
        assertThat(cache.getLastPrice(7)).isEqualTo(99_503_906_250L);
        assertThat(text("SELECT last_update_source FROM market_reference_prices WHERE instrument_id = 7"))
                .isEqualTo("RFQ");
    }

    /// T-0307 (ADR 049): the audit store writes the records of the migrated table (V15's columns) and
    /// the source's position in one transaction; a replay of the same position writes nothing.
    @Test
    @DisplayName("the audit store writes trade records and the position")
    void theAuditStoreWritesTradeRecordsAndThePosition() throws Exception {
        JdbcAuditStore store = new JdbcAuditStore(ds);
        TradeRecord rfq = new TradeRecord(TradeRecord.RFQ, 2, 77L, 0L, 3L, 5, 42, 0, 99_515_625_000L, 100L, 100L, 0L,
                1_762_200_000_000L, 20_251_103, TradeRecord.SOURCE_RFQ, 1L, 0L, 0, 0L, 0L);
        store.write(List.of(rfq), TradeRecord.SOURCE_RFQ, 1L);
        store.write(List.of(rfq), TradeRecord.SOURCE_RFQ, 2L);

        assertThat(count("SELECT COUNT(*) FROM market_trade_records WHERE fill_price = 99.515625"))
                .as("one row: the repeat is a duplicate").isEqualTo(1);
        assertThat(text("SELECT mechanism FROM market_trade_records WHERE trade_id = 77")).isEqualTo("RFQ");
        assertThat(count("SELECT trade_date FROM market_trade_records WHERE trade_id = 77")).isEqualTo(20_251_103);
        assertThat(count("SELECT position FROM audit_watermarks WHERE shard_id = 15")).isEqualTo(2);
        assertThat(store.position(TradeRecord.SOURCE_RFQ)).isEqualTo(2L);
    }

    /// T-0524 (ADR 063, section 3): V24 keys the records of a matching cluster's output by their identity, and keeps
    /// each shard's place with them; the two sides of one fill (one command, counts 1 and 2) are two rows, and a
    /// batch read again writes nothing.
    @Test
    @DisplayName("T-0524: the audit store keys output records by identity and keeps the shard's place")
    void theAuditStoreKeysOutputRecordsByIdentity() throws Exception {
        JdbcAuditStore store = new JdbcAuditStore(ds);
        com.soliscode.market.audit.OutputPlace one = new com.soliscode.market.audit.OutputPlace(0x5eedL, 0x5eedL, 2,
                40L, 1, 90L, 9_000L);
        com.soliscode.market.audit.OutputPlace two = new com.soliscode.market.audit.OutputPlace(0x5eedL, 0x5eedL, 2,
                40L, 2, 91L, 9_000L);
        List<TradeRecord> sides = new java.util.ArrayList<>();
        for (final com.soliscode.market.audit.OutputPlace at : List.of(one, two)) {
            sides.add(new TradeRecord(TradeRecord.ORDER_BOOK, 2, 5L, 0L, at.count(), 5, 42, at.count() - 1,
                    99_515_625_000L, 100L, 100L, 0L, 1_762_200_000_000L, 20_251_103, at.shard(),
                    at.commandNumber(), at.incarnation(), at.count(), at.recordNumber(), at.logPosition()));
        }
        store.writeOutput(sides, List.of(two));
        store.writeOutput(sides, List.of(two));

        assertThat(count("SELECT COUNT(*) FROM market_trade_records WHERE shard_id = 2 AND seq_no = 40"))
                .as("two sides, once each").isEqualTo(2);
        assertThat(count("SELECT MAX(record_no) FROM market_trade_records WHERE shard_id = 2")).isEqualTo(91);
        assertThat(store.outputPlace(2, 0x5eedL)).isEqualTo(two);
        assertThat(store.outputPlace(2, 0x1L)).isNull();
    }

    /// T-0309 (RQ-9): V16's table takes the best-execution records, once across a replay, and the reader
    /// finds one by its RFQ and a date's a page at a time, on each database.
    @Test
    @DisplayName("the audit store writes best execution records and the reader reads them back")
    void theAuditStoreWritesBestExecutionRecordsAndTheReaderReadsThemBack() throws Exception {
        JdbcAuditStore store = new JdbcAuditStore(ds);
        List<BestExecutionRecord> batch = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            RfqBestExecution r = new RfqBestExecution(1L, i, 5, 0, 10L, 1, 40, 2, 9, 0, 0, "BEST_PRICE", 500L,
                    2_000L, 3_000L + i, 2_500L + i, RfqBestExecutionView.OUTCOME_TRADED, "", 88L, 7L, 99_515_625_000L,
                    10L, 99_000_000_000L, 8L, 2, 2, 2, 2, 0, 0, false, "R" + i, "REQ", "qr-" + i,
                    List.of(new RfqBestExecution.Dealer(41, 3, true, false, 1_000L, "DLR")),
                    List.of(new RfqBestExecution.QuoteLine(7L, 41, 3, 1, 99_000_000_000L, 99_515_625_000L, 10L, 10L,
                            0L, 1_000L, 0L, RfqBestExecutionView.END_EXECUTED, 1, 1, 1, "Q7", "DLR", "d-7")));
            batch.add(new BestExecutionRecord(r, 20_251_103, TradeRecord.SOURCE_RFQ, i));
        }
        store.write(batch, TradeRecord.SOURCE_RFQ, 3L);
        store.write(batch, TradeRecord.SOURCE_RFQ, 3L);

        assertThat(count("SELECT COUNT(*) FROM market_rfq_best_execution")).as("a replay writes nothing").isEqualTo(3);
        JdbcBestExecutionRecords reader = new JdbcBestExecutionRecords(ds);
        assertThat(reader.find(2L)).get().satisfies(r -> {
            assertThat(r.quoteReqId()).isEqualTo("qr-2");
            assertThat(r.quotes().get(0).dealerQuoteId()).isEqualTo("d-7");
            assertThat(r.coverPrice()).isEqualTo(99_000_000_000L);
        });
        RfqBestExecutionRecords.Page first = reader.forDate(LocalDate.of(2025, 11, 3), 0, 2);
        assertThat(first.records()).extracting(RfqBestExecution::rfqId).containsExactly(1L, 2L);
        assertThat(first.more()).isTrue();
        assertThat(reader.forDate(LocalDate.of(2025, 11, 3), 2, 2).records()).extracting(RfqBestExecution::rfqId)
                .containsExactly(3L);
    }

    /// T-0617 (ADR 067, section 4): V25 keys the best-execution rows of RFQ's output by their record's identity:
    /// the same command number in another log is another row, a batch read again writes nothing, and RFQ's place
    /// (shard 15) is kept with them.
    @Test
    @DisplayName("T-0617: the audit store keys RFQ's best-execution rows by identity and keeps RFQ's place")
    void theAuditStoreKeysBestExecutionRowsByIdentity() throws Exception {
        JdbcAuditStore store = new JdbcAuditStore(ds);
        List<BestExecutionRecord> batch = new ArrayList<>();
        com.soliscode.market.audit.OutputPlace last = null;
        for (int i = 1; i <= 2; i++) {
            RfqBestExecution r = new RfqBestExecution(1L, i, 5, 0, 10L, 1, 40, 2, 9, 0, 0, "BEST_PRICE", 500L,
                    2_000L, 3_000L + i, 2_500L + i, RfqBestExecutionView.OUTCOME_TRADED, "", 88L, 7L, 99_515_625_000L,
                    10L, 99_000_000_000L, 8L, 2, 2, 2, 2, 0, 0, false, "R" + i, "REQ", "qr-" + i, List.of(),
                    List.of());
            long incarnation = 0x5eedL + i; // the same command number and count in two logs
            last = new com.soliscode.market.audit.OutputPlace(incarnation, incarnation, TradeRecord.SOURCE_RFQ, 40L,
                    3, 100L + i, 4_000L + i);
            batch.add(new BestExecutionRecord(r, 20_251_103, TradeRecord.SOURCE_RFQ, 40L, incarnation, 3, 100L + i,
                    4_000L + i));
        }
        store.writeOutput(batch, List.of(last));
        store.writeOutput(batch, List.of(last));

        assertThat(count("SELECT COUNT(*) FROM market_rfq_best_execution WHERE shard_id = 15 AND seq_no = 40"))
                .as("two logs' rows, once each").isEqualTo(2);
        assertThat(count("SELECT record_number FROM market_rfq_best_execution WHERE log_incarnation = "
                + (0x5eedL + 2))).isEqualTo(102);
        assertThat(count("SELECT log_position FROM market_rfq_best_execution WHERE log_incarnation = "
                + (0x5eedL + 2))).isEqualTo(4_002);
        assertThat(count("SELECT record_n FROM market_rfq_best_execution WHERE log_incarnation = "
                + (0x5eedL + 1))).isEqualTo(3);
        assertThat(store.outputPlace(TradeRecord.SOURCE_RFQ, 0x5eedL + 2)).isEqualTo(last);
    }

    private long count(final String sql) throws SQLException {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).as(sql).isTrue();
            return rs.getLong(1);
        }
    }

    private String text(final String sql) throws SQLException {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).as(sql).isTrue();
            return rs.getString(1);
        }
    }

    /// A catalog of one key.
    private record OneKey(ConfigKey<?> key) implements ConfigKeyCatalog {
        @Override
        public Optional<ConfigKey<?>> find(final String name) {
            return name.equals(key.name()) ? Optional.of(key) : Optional.empty();
        }

        @Override
        public Collection<ConfigKey<?>> all() {
            return List.of(key);
        }
    }
}
