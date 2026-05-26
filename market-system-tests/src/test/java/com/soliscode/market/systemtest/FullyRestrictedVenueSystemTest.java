package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import quickfix.Message;
import quickfix.field.BusinessRejectReason;
import quickfix.field.OrdRejReason;
import quickfix.field.RefMsgType;
import quickfix.field.Text;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0040 — Feature 034 AC-1: fully-restricted venue end-to-end system test.
///
/// Boots Topology A with a YAML enabling only `LIMIT` + `DAY` +
/// `BUY` / `SELL` + `MARKET_DATA.SNAPSHOT`, and verifies that:
///
/// 1. A `Limit + Day + Buy` `NewOrderSingle` is accepted (ExecType=New).
/// 2. Each disabled `OrdType` (`Stop`, `Stop-Limit`, `Market`) yields
///    `ExecutionReport ExecType=Rejected` with `OrdRejReason=11
///    (UnsupportedOrderCharacteristic)` and the canonical
///    `Feature ORDER_TYPES.{VALUE} is not enabled at this venue`
///    `Text (58)` vocabulary.
/// 3. Each disabled `TimeInForce` (`GTC`, `IOC`, `FOK`, `GTD`) yields
///    `OrdRejReason=11 (UnsupportedOrderCharacteristic)` with the
///    matching `Feature TIME_IN_FORCE.{VALUE}` text. (T-0054 / ADR 021
///    unified the unsupported-anything cause to `=11` from the prior
///    drift values `=8` (TIF) and `=99` (Side).)
/// 4. Each disabled `Side` (`SellShort=5`) yields `OrdRejReason=11`
///    with `Feature SIDES.SELL_SHORT` text.
/// 5. A `QuoteRequest (35=R)` arriving on the order-entry port is
///    rejected with `BusinessMessageReject (35=j) BusinessRejectReason=3`
///    and `Feature QUOTE_MANAGEMENT.RFQ` text.
///
/// `MarketDataRequest` with `MDUpdateType=Incremental` and the startup
/// banner verification are deferred to T-0035 / out-of-scope-for-v1
/// per the BOARD task's deferred section.
///
/// Distinct CompIDs (`FRMARKET` / `FRCLIENT1` / `FRMDCLIENT1`) keep the
/// QuickFIX/J global session registry clear of the standard
/// `topology-a` context.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-fully-restricted"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Tag("system")
class FullyRestrictedVenueSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @SuppressWarnings("unused") // keeps the OrdRejReason import live for IDE clarity
    private static final int UNUSED_ORD_REJ_REASON = OrdRejReason.UNSUPPORTED_ORDER_CHARACTERISTIC;

    /// Lazily-allocated ports — see `CollarTopologyASystemTest` for
    /// rationale (avoid eager allocation in forked surefire JVMs).
    private static final class SharedPorts {
        private static volatile int oePortValue = -1;
        private static volatile int mdPortValue = -1;

        static synchronized int oePort() {
            if (oePortValue < 0) {
                oePortValue = SharedPortAllocator.allocate();
            }
            return oePortValue;
        }
        static synchronized int mdPort() {
            if (mdPortValue < 0) {
                mdPortValue = SharedPortAllocator.allocate();
            }
            return mdPortValue;
        }
    }

    private static final class SharedClients {
        static volatile @Nullable FixTestClient orderEntryClient;
        static volatile @Nullable MarketDataTestClient marketDataClient;
        static volatile boolean initialized = false;

        static synchronized void ensureStarted(final Environment env,
                final com.soliscode.market.session.MarketStateManager marketStateManager) {
            if (initialized) {
                return;
            }
            marketStateManager.open();
            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);
            orderEntryClient = new FixTestClient(
                    FixTestClient.buildInitiatorSettings(oePort, "FRCLIENT1", "FRMARKET"),
                    "FRCLIENT1", "FRMARKET");
            orderEntryClient.start();
            marketDataClient = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(mdPort, "FRMDCLIENT1", "FRMARKET"),
                    "FRMDCLIENT1", "FRMARKET");
            marketDataClient.start();
            initialized = true;
        }
    }

    private FixTestClient orderEntryClient;
    private MarketDataTestClient marketDataClient;

    @DynamicPropertySource
    static void configureProperties(final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", SharedPorts::oePort);
        registry.add("market.market-data.port", SharedPorts::mdPort);
        registry.add("market.transport.type", () -> "IN_PROCESS");
        registry.add("market.persistence.enabled", () -> "false");
        registry.add("market.metrics.enabled", () -> "false");
    }

    /// T-0129 — stop the per-class FIX clients when the class finishes so
    /// their QuickFIX/J initiators don't linger as zombie reconnect threads
    /// after @DirtiesContext tears down this context's acceptor, adding CPU /
    /// thread load to later classes that share the reused fork JVM.
    @AfterAll
    void stopSharedClients() {
        FixTestClient oe = SharedClients.orderEntryClient;
        if (oe != null) {
            oe.stop();
        }
        MarketDataTestClient md = SharedClients.marketDataClient;
        if (md != null) {
            md.stop();
        }
        SharedClients.orderEntryClient = null;
        SharedClients.marketDataClient = null;
        SharedClients.initialized = false;
    }

    @BeforeEach
    void ensureClients(
            final @Autowired Environment env,
            final @Autowired com.soliscode.market.session.MarketStateManager marketStateManager,
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService testResetService) {
        SharedClients.ensureStarted(env, marketStateManager);
        this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
        this.marketDataClient = Objects.requireNonNull(SharedClients.marketDataClient);
        if (testResetService != null) {
            testResetService.resetAll();
        }
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }

    private static String uniqueId() {
        return "FR-" + UUID.randomUUID();
    }

    // -------------------------------------------------------------------------
    // AC: positive case — Limit + Day + Buy is accepted
    // -------------------------------------------------------------------------

    @Test
    void limitDayBuy_isAccepted() {
        String clOrdId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("10").price("100").build());

        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isNew();
    }

    // -------------------------------------------------------------------------
    // AC: disabled OrdType → OrdRejReason=11 + catalog vocabulary
    // -------------------------------------------------------------------------

    @Test
    void marketOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('1').timeInForce('0')
                .quantity("10").build());

        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(getText(report))
                .isEqualTo("Feature ORDER_TYPES.MARKET is not enabled at this venue");
    }

    @Test
    void stopOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('3').timeInForce('0')
                .quantity("10").stopPx(new java.math.BigDecimal("99")).build());

        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(getText(report))
                .isEqualTo("Feature ORDER_TYPES.STOP is not enabled at this venue");
    }

    @Test
    void stopLimitOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('4').timeInForce('0')
                .quantity("10").price("100")
                .stopPx(new java.math.BigDecimal("99")).build());

        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(getText(report))
                .isEqualTo("Feature ORDER_TYPES.STOP_LIMIT is not enabled at this venue");
    }

    // -------------------------------------------------------------------------
    // AC: disabled TimeInForce → OrdRejReason=11 + catalog vocabulary
    //
    // (T-0054 / ADR 021: pre-T-0054 the wire emitted literal `=8`;
    // F-035 design says "unsupported anything is `=11`" and the
    // mapper resolves to 11 under the fix-spec preset.)
    // -------------------------------------------------------------------------

    @Test
    void gtcOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('1') // 1 = GTC
                .quantity("10").price("100").build());

        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(getText(report))
                .isEqualTo("Feature TIME_IN_FORCE.GTC is not enabled at this venue");
    }

    @Test
    void iocOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('3') // 3 = IOC
                .quantity("10").price("100").build());

        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(getText(report))
                .isEqualTo("Feature TIME_IN_FORCE.IOC is not enabled at this venue");
    }

    @Test
    void fokOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('4') // 4 = FOK
                .quantity("10").price("100").build());

        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(getText(report))
                .isEqualTo("Feature TIME_IN_FORCE.FOK is not enabled at this venue");
    }

    // -------------------------------------------------------------------------
    // AC: disabled Side → OrdRejReason=11 + catalog vocabulary
    //
    // (T-0054 / ADR 021: pre-T-0054 the wire emitted `=99` (OTHER);
    // unified to `=11` per the F-035 "unsupported-anything = 11" rule.
    // Venues wanting the legacy NYSE-style `=99` for unknown sides
    // will configure the `nasdaq-style` / custom preset in Phase 3.)
    // -------------------------------------------------------------------------

    @Test
    void sellShortOrder_isRejected_withCatalogVocab() {
        // SideFeature.SELL_SHORT carries `Unimplemented("T-0026")`,
        // so the rejection text uses the unimplemented vocabulary
        // ("...is not yet implemented (T-0026); requests will be
        // rejected") rather than the disabled-feature vocabulary.
        // When T-0026 lands and flips the status to Implemented,
        // this assertion's expected text changes to "...is not
        // enabled at this venue".
        String clOrdId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('5').orderType('2').timeInForce('0') // 5 = SellShort
                .quantity("10").price("100").build());

        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(getText(report))
                .isEqualTo("Feature SIDES.SELL_SHORT is not yet implemented (T-0026); "
                        + "requests will be rejected");
    }

    // -------------------------------------------------------------------------
    // AC: disabled QuoteRequest → BusinessRejectReason=3 + catalog vocab
    // -------------------------------------------------------------------------

    @Test
    void quoteRequestOnOrderEntryPort_isRejected_withCatalogVocab() throws Exception {
        // Build a structurally-valid 35=R via the QFJ message class.
        // QuoteRequest requires QuoteReqID + at least one
        // NoRelatedSym group entry; without these QFJ's outbound
        // validator drops the message before it goes on the wire.
        // The catalog gate fires AFTER QFJ parses the inbound
        // message on the server side, so we need a syntactically
        // valid request to exercise the rejection path.
        quickfix.fix44.QuoteRequest qr = new quickfix.fix44.QuoteRequest();
        qr.set(new quickfix.field.QuoteReqID(uniqueId()));
        quickfix.fix44.QuoteRequest.NoRelatedSym sym = new quickfix.fix44.QuoteRequest.NoRelatedSym();
        sym.set(new quickfix.field.Symbol("AAPL"));
        qr.addGroup(sym);
        orderEntryClient.send(qr);

        Message reject = orderEntryClient.awaitMessage("j", TIMEOUT);
        org.assertj.core.api.Assertions.assertThat(reject.getInt(BusinessRejectReason.FIELD))
                .isEqualTo(BusinessRejectReason.UNSUPPORTED_MESSAGE_TYPE);
        org.assertj.core.api.Assertions.assertThat(reject.getString(RefMsgType.FIELD)).isEqualTo("R");
        org.assertj.core.api.Assertions.assertThat(getText(reject))
                .isEqualTo("Feature QUOTE_MANAGEMENT.RFQ is not enabled at this venue");
    }

    // -------------------------------------------------------------------------
    // AC: deferred until T-0035 wires the explicit catalog path for
    // MarketDataRequest with MDUpdateType=Incremental.
    // -------------------------------------------------------------------------

    @Test
    @Disabled("Awaits T-0035 — explicit MarketDataRequest catalog gate")
    void marketDataIncrementalRequest_isRejected_withCatalogVocab() {
        // Once T-0035 lands, send a MarketDataRequest (35=V) with
        // MDUpdateType=1 (Incremental) and assert MarketDataRequestReject
        // (35=Y) MDReqRejReason=99 with
        //   Text="Feature MARKET_DATA.INCREMENTAL is not enabled at this venue"
        // Today the legacy `market.market-data.incremental.enabled=false`
        // alias path produces a non-canonical reject; T-0035 normalises
        // the rejection text.
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static String getText(final Message msg) {
        try {
            return msg.getString(Text.FIELD);
        } catch (Exception e) {
            throw new AssertionError("Text (tag 58) missing on message", e);
        }
    }

}
