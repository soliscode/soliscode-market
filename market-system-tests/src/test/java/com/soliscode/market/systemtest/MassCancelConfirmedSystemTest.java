package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.List;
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
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.ExecType;
import quickfix.field.MassCancelRequestType;
import quickfix.field.MassCancelResponse;
import quickfix.field.MsgType;
import quickfix.field.Symbol;
import quickfix.field.TotalAffectedOrders;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0041 — Configurable `TotalAffectedOrders` semantics on
/// `OrderMassCancelReport (35=r)`, `CONFIRMED` branch.
///
/// Boots Topology A with `market.session.mass-cancel.total-affected-semantics=CONFIRMED`
/// and verifies end-to-end through QuickFIX/J that the 35=r summary
/// is emitted AFTER all per-order `ExecType=4 (Canceled)` reports.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-mass-cancel-confirmed"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Tag("system")
class MassCancelConfirmedSystemTest {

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
                    FixTestClient.buildInitiatorSettings(oePort, "MCCLIENT1", "MCMARKET"),
                    "MCCLIENT1", "MCMARKET");
            orderEntryClient.start();
            marketDataClient = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(mdPort, "MCMDCLIENT1", "MCMARKET"),
                    "MCMDCLIENT1", "MCMARKET");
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
        return "MC-" + UUID.randomUUID();
    }

    /// Builds a `35=q OrderMassCancelRequest` with
    /// `MassCancelRequestType=1 (CancelOrdersForASecurity)` for the
    /// given symbol.
    private static Message massCancelPerSecurity(final String clOrdId, final String symbol) {
        Message msg = new Message();
        msg.getHeader().setField(new MsgType("q"));
        msg.setString(ClOrdID.FIELD, clOrdId);
        msg.setChar(MassCancelRequestType.FIELD, '1');
        msg.setString(Symbol.FIELD, symbol);
        return msg;
    }

    @Test
    void confirmed_perSecurity_35rEmittedAfterAllEr4Reports() throws Exception {
        // Seed two resting buy orders for AAPL.
        String orderA = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderA).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("100").price("50")
                .build());
        assertThat(orderEntryClient.awaitExecReport(orderA, TIMEOUT)).isNew();

        String orderB = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderB).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("200").price("49")
                .build());
        assertThat(orderEntryClient.awaitExecReport(orderB, TIMEOUT)).isNew();

        // Clear captured so the assertions below see only the
        // mass-cancel response stream.
        orderEntryClient.clearCaptured();

        // Send 35=q per-security for AAPL.
        String massCancelId = uniqueId();
        orderEntryClient.send(massCancelPerSecurity(massCancelId, "AAPL"));

        // Wait for the 35=r summary — by spec it arrives AFTER both
        // per-order ER=4 reports under CONFIRMED.
        Message massCancelReport = orderEntryClient.awaitMessage("r", TIMEOUT);
        org.assertj.core.api.Assertions.assertThat(massCancelReport.getString(ClOrdID.FIELD)).isEqualTo(massCancelId);
        org.assertj.core.api.Assertions.assertThat(massCancelReport.getChar(MassCancelResponse.FIELD)).isEqualTo('1');
        org.assertj.core.api.Assertions.assertThat(massCancelReport.getInt(TotalAffectedOrders.FIELD)).isEqualTo(2);

        // QFJ's MINA message processor adds to the test client's
        // capturedMessages in wire order, but `awaitMessage("r")`
        // may return as soon as the 35=r snapshot includes it —
        // before the trailing fromApp callbacks for the per-order
        // ER=4s have necessarily run on slower hardware. Spin
        // briefly until both ER=4s are in the captured stream.
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        int er4SeenSoFar = 0;
        while (er4SeenSoFar < 2 && System.nanoTime() < deadline) {
            er4SeenSoFar = countEr4(orderEntryClient.capturedMessages());
            if (er4SeenSoFar < 2) {
                java.util.concurrent.locks.LockSupport.parkNanos(
                    java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(20));
            }
        }

        // Verify ordering: every ExecType=4 report must precede the
        // 35=r summary in the captured-message stream.
        List<Message> captured = orderEntryClient.capturedMessages();
        int massCancelIdx = -1;
        int er4Count = 0;
        int lastEr4Idx = -1;
        for (int i = 0; i < captured.size(); i++) {
            Message m = captured.get(i);
            String msgType = m.getHeader().getString(MsgType.FIELD);
            if ("r".equals(msgType)) {
                massCancelIdx = i;
            } else if ("8".equals(msgType)
                    && m.isSetField(ExecType.FIELD)
                    && m.getChar(ExecType.FIELD) == '4') {
                er4Count++;
                lastEr4Idx = i;
            }
        }
        org.assertj.core.api.Assertions.assertThat(er4Count).isEqualTo(2);
        org.assertj.core.api.Assertions.assertThat(massCancelIdx).isPositive();
        org.assertj.core.api.Assertions.assertThat(massCancelIdx).isGreaterThan(lastEr4Idx);
    }

    private static int countEr4(final List<Message> captured) throws Exception {
        int n = 0;
        for (Message m : captured) {
            String msgType = m.getHeader().getString(MsgType.FIELD);
            if ("8".equals(msgType)
                    && m.isSetField(ExecType.FIELD)
                    && m.getChar(ExecType.FIELD) == '4') {
                n++;
            }
        }
        return n;
    }
}
