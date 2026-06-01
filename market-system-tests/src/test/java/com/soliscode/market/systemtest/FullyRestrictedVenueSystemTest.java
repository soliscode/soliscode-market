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
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import io.aeron.driver.MediaDriver;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0040 — Feature 034 AC-1: fully-restricted venue end-to-end system test.
///
/// Boots Topology A with a YAML enabling only `LIMIT` + `DAY` +
/// `BUY` / `SELL` + `MARKET_DATA.SNAPSHOT`, and verifies that:
///
/// 1. A `Limit + Day + Buy` `NewOrderSingle` is accepted.
/// 2. Each disabled `OrdType`, `TimeInForce`, `Side` yields
///    `ExecType=Rejected` with `OrdRejReason=11` and the canonical
///    catalog vocabulary in `Text (58)`.
/// 3. A `QuoteRequest (35=R)` on the order-entry port is rejected with
///    `BusinessMessageReject (35=j) BusinessRejectReason=3`.
///
/// T-0131 / T-0135 — transport migrated to Artio (reject-ER and
/// business-message-reject paths previously blocked by the
/// concurrent-`trySend` IOOB now serialise via `synchronized (session)`).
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

    // Topology A's session-layer Artio engine binds OE on streams 13/14
    // (mirrors ExecInstCancelReplacePolicySystemTest's pinning).
    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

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
        static volatile @Nullable ArtioFixTestClient orderEntryClient;
        static volatile @Nullable ArtioMarketDataTestClient marketDataClient;
        static volatile boolean initialized = false;

        static synchronized void ensureStarted(final Environment env,
                final com.soliscode.market.session.MarketStateManager marketStateManager,
                final MediaDriver mediaDriver) {
            if (initialized) {
                return;
            }
            marketStateManager.open();
            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

            ArtioFixTestClient oe = new ArtioFixTestClient(
                    "localhost", oePort, "ARTIOFRCLIENT1", "FRMARKET",
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            oe.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            oe.start();
            orderEntryClient = oe;

            ArtioMarketDataTestClient md = new ArtioMarketDataTestClient(
                    "localhost", mdPort, "ARTIOFRMDCLIENT1", "FRMARKET",
                    ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            md.start();
            marketDataClient = md;

            initialized = true;
        }
    }

    private ArtioFixTestClient orderEntryClient;
    private ArtioMarketDataTestClient marketDataClient;

    @DynamicPropertySource
    static void configureProperties(final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", SharedPorts::oePort);
        registry.add("market.market-data.port", SharedPorts::mdPort);
        registry.add("market.transport.type", () -> "IN_PROCESS");
        registry.add("market.persistence.enabled", () -> "false");
        registry.add("market.metrics.enabled", () -> "false");
    }

    /// T-0129 — stop the per-class FIX clients when the class finishes so
    /// their initiators don't linger as zombie reconnect threads after
    /// @DirtiesContext tears down this context's acceptor.
    @AfterAll
    void stopSharedClients() {
        ArtioFixTestClient oe = SharedClients.orderEntryClient;
        if (oe != null) {
            oe.stop();
        }
        ArtioMarketDataTestClient md = SharedClients.marketDataClient;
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
            final @Autowired MediaDriver mediaDriver,
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService testResetService) {
        SharedClients.ensureStarted(env, marketStateManager, mediaDriver);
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
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("10").price("100").build(), clOrdId);

        FixView report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isNew();
    }

    // -------------------------------------------------------------------------
    // AC: disabled OrdType → OrdRejReason=11 + catalog vocabulary
    // -------------------------------------------------------------------------

    @Test
    void marketOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('1').timeInForce('0')
                .quantity("10").build(), clOrdId);

        FixView report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature ORDER_TYPES.MARKET is not enabled at this venue");
    }

    @Test
    void stopOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('3').timeInForce('0')
                .quantity("10").stopPx(new java.math.BigDecimal("99")).build(), clOrdId);

        FixView report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature ORDER_TYPES.STOP is not enabled at this venue");
    }

    @Test
    void stopLimitOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('4').timeInForce('0')
                .quantity("10").price("100")
                .stopPx(new java.math.BigDecimal("99")).build(), clOrdId);

        FixView report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature ORDER_TYPES.STOP_LIMIT is not enabled at this venue");
    }

    // -------------------------------------------------------------------------
    // AC: disabled TimeInForce → OrdRejReason=11 + catalog vocabulary
    // -------------------------------------------------------------------------

    @Test
    void gtcOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('1') // 1 = GTC
                .quantity("10").price("100").build(), clOrdId);

        FixView report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature TIME_IN_FORCE.GTC is not enabled at this venue");
    }

    @Test
    void iocOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('3') // 3 = IOC
                .quantity("10").price("100").build(), clOrdId);

        FixView report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature TIME_IN_FORCE.IOC is not enabled at this venue");
    }

    @Test
    void fokOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('4') // 4 = FOK
                .quantity("10").price("100").build(), clOrdId);

        FixView report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature TIME_IN_FORCE.FOK is not enabled at this venue");
    }

    // -------------------------------------------------------------------------
    // AC: disabled Side → OrdRejReason=11 + catalog vocabulary
    // -------------------------------------------------------------------------

    @Test
    void sellShortOrder_isRejected_withCatalogVocab() {
        String clOrdId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL")
                .side('5').orderType('2').timeInForce('0') // 5 = SellShort
                .quantity("10").price("100").build(), clOrdId);

        FixView report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasOrdRejReason(11);
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Feature SIDES.SELL_SHORT is not yet implemented (T-0026); "
                        + "requests will be rejected");
    }

    // -------------------------------------------------------------------------
    // AC: disabled QuoteRequest → BusinessRejectReason=3 + catalog vocab
    // -------------------------------------------------------------------------

    @Test
    void quoteRequestOnOrderEntryPort_isRejected_withCatalogVocab() {
        // Build a structurally-valid 35=R via the Artio builder. The catalog
        // gate fires AFTER the server-side decoder accepts the inbound
        // message, so we need a syntactically valid request to exercise
        // the rejection path.
        orderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(uniqueId())
                .symbol("AAPL")
                .build());

        FixView reject = orderEntryClient.awaitMessage("j", TIMEOUT);
        // BusinessRejectReason=3 (UNSUPPORTED_MESSAGE_TYPE)
        org.assertj.core.api.Assertions.assertThat(reject.getInt(FixTags.BUSINESS_REJECT_REASON))
                .isEqualTo(3);
        org.assertj.core.api.Assertions.assertThat(reject.getString(FixTags.REF_MSG_TYPE))
                .isEqualTo("R");
        org.assertj.core.api.Assertions.assertThat(reject.getString(FixTags.TEXT))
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
        // (35=Y) MDReqRejReason=99.
    }
}
