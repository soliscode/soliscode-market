/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import com.soliscode.market.test.fix.builder.ArtioOrderMassCancelRequestBuilder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0041 — Configurable `TotalAffectedOrders` semantics on
/// `OrderMassCancelReport (35=r)`, `DISPATCHED` branch.
///
/// Boots Topology A with `market.session.mass-cancel.total-affected-semantics=DISPATCHED`
/// and verifies that the 35=r summary is emitted IMMEDIATELY after the
/// per-order Cancels are dispatched — before the matching engine's
/// per-order `ExecType=4 (Canceled)` reports flow back. This is T-0029's
/// shipped behaviour, made explicit here so the ordering invariant is
/// regression-tested alongside the CONFIRMED branch.
///
/// T-0131 — transport migrated to Artio.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-mass-cancel-dispatched"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Tag("system")
class MassCancelDispatchedSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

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
                final MediaDriver mediaDriver,
                final org.springframework.context.ConfigurableApplicationContext ctx) {
            if (initialized) {
                return;
            }
            marketStateManager.open();
            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

            ArtioFixTestClient oe = new ArtioFixTestClient(
                    "localhost", oePort, "ARTIOMTCLIENT1", "MTMARKET",
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            oe.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            oe.start();
            orderEntryClient = oe;

            ArtioMarketDataTestClient md = new ArtioMarketDataTestClient(
                    "localhost", mdPort, "ARTIOMTMTCLIENT1", "MTMARKET",
                    ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            md.start();
            // T-0208: a 35=V sent before the venue's MD library acquires the session is dropped.
            com.soliscode.market.test.ArtioVenueSessions.awaitMdAcquired(ctx, "MTMARKET", "ARTIOMTMTCLIENT1",
                    java.time.Duration.ofSeconds(10));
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
            final @Autowired org.springframework.context.ConfigurableApplicationContext ctx,
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService testResetService) {
        SharedClients.ensureStarted(env, marketStateManager, mediaDriver, ctx);
        this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
        this.marketDataClient = Objects.requireNonNull(SharedClients.marketDataClient);
        if (testResetService != null) {
            testResetService.resetAll();
        }
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }

    private static String uniqueId() {
        return "MD-" + UUID.randomUUID();
    }

    private static Encoder massCancelPerSecurity(final String clOrdId, final String symbol) {
        return ArtioOrderMassCancelRequestBuilder.create()
                .clOrdId(clOrdId)
                .massCancelRequestType('1')
                .symbol(symbol)
                .build();
    }

    @Test
    @DisplayName("dispatched per security 35r emitted before er 4 reports")
    void dispatchedPerSecurity35rEmittedBeforeEr4Reports() throws Exception {
        // Seed two resting buy orders for AAPL.
        String orderA = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderA).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("100").price("50")
                .build(), orderA);
        assertThat(orderEntryClient.awaitExecReport(orderA, TIMEOUT)).isNew();

        String orderB = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderB).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("200").price("49")
                .build(), orderB);
        assertThat(orderEntryClient.awaitExecReport(orderB, TIMEOUT)).isNew();

        orderEntryClient.clearCaptured();

        // Send 35=q per-security for AAPL.
        String massCancelId = uniqueId();
        orderEntryClient.send(massCancelPerSecurity(massCancelId, "AAPL"));

        // Wait for the 35=r summary AND for both per-order ER=4
        // reports to land. Under DISPATCHED the 35=r is emitted
        // first, but in a real system both arrive in quick succession
        // and the test must wait for both to assert ordering.
        FixView massCancelReport = orderEntryClient.awaitMessage("r", TIMEOUT);
        org.assertj.core.api.Assertions.assertThat(massCancelReport.getString(FixTags.CL_ORD_ID))
                .isEqualTo(massCancelId);
        org.assertj.core.api.Assertions.assertThat(massCancelReport.getChar(FixTags.MASS_CANCEL_RESPONSE))
                .isEqualTo('1');
        org.assertj.core.api.Assertions.assertThat(massCancelReport.getInt(FixTags.TOTAL_AFFECTED_ORDERS))
                .isEqualTo(2);

        // Per-order ER=4 reports may still be in flight on the
        // matching/response thread; await both to ensure the
        // captured-message list is complete before asserting order.
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        int er4Count = 0;
        while (er4Count < 2 && System.nanoTime() < deadline) {
            er4Count = countEr4(orderEntryClient.capturedMessages());
            if (er4Count < 2) {
                java.util.concurrent.locks.LockSupport.parkNanos(
                    java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(20));
            }
        }
        org.assertj.core.api.Assertions.assertThat(er4Count).isEqualTo(2);

        // Verify ordering: 35=r index < every ExecType=4 index in the
        // captured-message stream.
        List<FixView> captured = orderEntryClient.capturedMessages();
        int massCancelIdx = -1;
        int firstEr4Idx = -1;
        for (int i = 0; i < captured.size(); i++) {
            FixView m = captured.get(i);
            String msgType = m.msgType();
            if ("r".equals(msgType) && massCancelIdx < 0) {
                massCancelIdx = i;
            } else if ("8".equals(msgType)
                    && m.isSetField(FixTags.EXEC_TYPE)
                    && m.getChar(FixTags.EXEC_TYPE) == '4'
                    && firstEr4Idx < 0) {
                firstEr4Idx = i;
            }
        }
        // Both messages must be present; 35=r must precede the first ER=4.
        org.assertj.core.api.Assertions.assertThat(massCancelIdx).isNotNegative();
        org.assertj.core.api.Assertions.assertThat(firstEr4Idx).isNotNegative();
        org.assertj.core.api.Assertions.assertThat(massCancelIdx).isLessThan(firstEr4Idx);
    }

    private static int countEr4(final List<FixView> captured) {
        int n = 0;
        for (final FixView m : captured) {
            String msgType = m.msgType();
            if ("8".equals(msgType)
                    && m.isSetField(FixTags.EXEC_TYPE)
                    && m.getChar(FixTags.EXEC_TYPE) == '4') {
                n++;
            }
        }
        return n;
    }
}
