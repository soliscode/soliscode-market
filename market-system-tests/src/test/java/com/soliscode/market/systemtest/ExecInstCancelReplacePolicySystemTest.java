/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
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
import com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import io.aeron.driver.MediaDriver;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0043 — Configurable `ExecInst` behaviour on `35=G`.
///
/// Boots Topology A with `market.session.exec-inst.cancel-replace-policy=ALLOW_CHANGE`
/// and verifies end-to-end:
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
///
/// T-0131 — transport migrated to Artio.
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

    // Topology A's session-layer Artio engine binds OE on streams 13/14
    // (mirrors IncrementalTopologyASystemTest's pinning).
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
                    "localhost", oePort, "ARTIOECCLIENT1", "ECMARKET",
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            oe.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            oe.start();
            orderEntryClient = oe;

            ArtioMarketDataTestClient md = new ArtioMarketDataTestClient(
                    "localhost", mdPort, "ARTIOECMDCLIENT1", "ECMARKET",
                    ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            md.start();
            // T-0208: a 35=V sent before the venue's MD library acquires the session is dropped.
            com.soliscode.market.test.ArtioVenueSessions.awaitMdAcquired(ctx, "ECMARKET", "ARTIOECMDCLIENT1",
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

    /// T-0129 — stop the per-class FIX clients when the class finishes so
    /// their initiators don't linger as zombie reconnect threads after
    /// @DirtiesContext tears down this context's acceptor, adding CPU /
    /// thread load to later classes that share the reused fork JVM.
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
        return "EC-" + UUID.randomUUID();
    }

    @Test
    @DisplayName("allow change replacement with different exec inst accepted")
    void allowChangeReplacementWithDifferentExecInstAccepted() throws Exception {
        // Seed a resting buy with DNI ('E') so the venue knows the order's flag set.
        String origId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("100").price("50")
                .execInst("E")
                .build(), origId);
        assertThat(orderEntryClient.awaitExecReport(origId, TIMEOUT)).isNew();

        // 35=G replace with a DIFFERENT ExecInst (DNR='F'). Under
        // ALLOW_CHANGE the replacement is accepted; under
        // REJECT_ON_CHANGE this would emit 35=9.
        String replaceId = uniqueId();
        orderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId).clOrdId(replaceId)
                .symbol("AAPL").side('1').orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("50"))
                .execInst("F")
                .build(), replaceId);

        FixView replaced = orderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);
        assertThat(replaced).hasExecType('5').hasClOrdId(replaceId);
        // Replace ER echoes the new flag set (T-0028 Phase F).
        org.assertj.core.api.Assertions.assertThat(replaced.getString(FixTags.EXEC_INST)).isEqualTo("F");
    }

    @Test
    @DisplayName("allow change replacement with disabled flag rejected by catalog")
    void allowChangeReplacementWithDisabledFlagRejectedByCatalog() throws Exception {
        // Seed a resting buy with PDI ('6') — enabled by the YAML.
        String origId = uniqueId();
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("100").price("50")
                .execInst("6")
                .build(), origId);
        assertThat(orderEntryClient.awaitExecReport(origId, TIMEOUT)).isNew();

        // 35=G replace with AON ('G') — catalog-disabled in the YAML.
        // Under ALLOW_CHANGE the catalog re-validation must reject.
        String replaceId = uniqueId();
        orderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId).clOrdId(replaceId)
                .symbol("AAPL").side('1').orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("50"))
                .execInst("G")
                .build(), replaceId);

        // Cancel/replace rejection arrives as 35=9.
        FixView reject = orderEntryClient.awaitMessage("9", TIMEOUT);
        org.assertj.core.api.Assertions.assertThat(reject.getString(FixTags.TEXT))
                .contains("EXEC_INST.AON");
    }
}
