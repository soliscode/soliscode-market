package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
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
import com.soliscode.market.test.fix.builder.OrderCancelReplaceRequestBuilder;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import quickfix.Message;
import quickfix.field.ExecInst;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0043 — Configurable `ExecInst` behaviour on `35=G`.
///
/// Boots Topology A with `market.session.exec-inst.cancel-replace-policy=ALLOW_CHANGE`
/// and verifies end-to-end through QuickFIX/J:
///
/// 1. A `35=G` whose `ExecInst (tag 18)` differs from the resting order's
///    flag set is accepted; the resting order's flag set is replaced and
///    the `35=8` Replace ER echoes the new flags.
/// 2. A `35=G` whose `ExecInst` carries a catalog-disabled flag is
///    rejected with `35=9 OrderCancelReject` carrying the canonical
///    catalog vocabulary in `Text (58)`.
///
/// The default `REJECT_ON_CHANGE` and `PRESERVE_ORIGINAL` branches are
/// covered by `FIXTranslatorExecInstTest` unit tests (T-0043 Phase C).
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-execinst-allow"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Tag("system")
class ExecInstCancelReplacePolicySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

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
                    FixTestClient.buildInitiatorSettings(oePort, "ECCLIENT1", "ECMARKET"),
                    "ECCLIENT1", "ECMARKET");
            orderEntryClient.start();
            marketDataClient = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(mdPort, "ECMDCLIENT1", "ECMARKET"),
                    "ECMDCLIENT1", "ECMARKET");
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
        return "EC-" + UUID.randomUUID();
    }

    @Test
    void allowChange_replacementWithDifferentExecInst_accepted() throws Exception {
        // Seed a resting buy with DNI ('E') so the venue knows the order's flag set.
        String origId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(origId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("100").price("50")
                .execInst("E")
                .build());
        assertThat(orderEntryClient.awaitExecReport(origId, TIMEOUT)).isNew();

        // 35=G replace with a DIFFERENT ExecInst (DNR='F'). Under
        // ALLOW_CHANGE the replacement is accepted; under
        // REJECT_ON_CHANGE this would emit 35=9.
        String replaceId = uniqueId();
        orderEntryClient.send(OrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId).clOrdId(replaceId)
                .symbol("AAPL").side('1').orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("50"))
                .execInst("F")
                .build());

        Message replaced = orderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);
        assertThat(replaced).hasExecType('5').hasClOrdId(replaceId);
        // Replace ER echoes the new flag set (T-0028 Phase F).
        org.assertj.core.api.Assertions.assertThat(replaced.getString(ExecInst.FIELD)).isEqualTo("F");
    }

    @Test
    void allowChange_replacementWithDisabledFlag_rejectedByCatalog() throws Exception {
        // Seed a resting buy with PDI ('6') — enabled by the YAML.
        String origId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(origId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("100").price("50")
                .execInst("6")
                .build());
        assertThat(orderEntryClient.awaitExecReport(origId, TIMEOUT)).isNew();

        // 35=G replace with AON ('G') — catalog-disabled in the YAML.
        // Under ALLOW_CHANGE the catalog re-validation must reject.
        String replaceId = uniqueId();
        orderEntryClient.send(OrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId).clOrdId(replaceId)
                .symbol("AAPL").side('1').orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("50"))
                .execInst("G")
                .build());

        // Cancel/replace rejection arrives as 35=9.
        Message reject = orderEntryClient.awaitMessage("9", TIMEOUT);
        org.assertj.core.api.Assertions.assertThat(reject.getString(quickfix.field.Text.FIELD))
                .contains("EXEC_INST.AON");
    }
}
