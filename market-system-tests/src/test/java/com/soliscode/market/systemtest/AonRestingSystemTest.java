/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0044 — System tests for the matching-engine All-Or-None facility.
///
/// AON ('G') orders must rest off-ladder when contra liquidity is insufficient,
/// then fully fill in a single sweep when liquidity becomes available. AON-IOC
/// (and AON-MARKET) reject on partial. AON is enabled in the default Topology A
/// catalog via `application-features-full.yml`.
///
/// T-0131 wave-3 migration — Artio-native client + builder; the
/// terminal-fill poll helper now works against `FixView` and the
/// Artio client's `awaitExecReportWithType`.
@Tag("system")
class AonRestingSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// AON-DAY against partial liquidity rests; subsequent contra liquidity
    /// of the remaining size lights it up and fills the full quantity in a
    /// single sweep, emitting one terminal ER `ExecType=F (Trade)` with
    /// `CumQty=100, LeavesQty=0`.
    @Test
    @DisplayName("aon day partial then full liquidity fills completely")
    void aonDayPartialThenFullLiquidityFillsCompletely() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String partialAskId = uniqueClOrdId();
        String aonId = uniqueClOrdId();
        String topUpAskId = uniqueClOrdId();

        // Resting sell from ARTIOCLIENT2 — only 40 lots
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(partialAskId).symbol("AAPL")
                .side('2').orderType('2').timeInForce('0')
                .quantity("40").price("100")
                .build(), partialAskId);
        client2.awaitExecReport(partialAskId, TIMEOUT);

        // AON BUY 100 @ 100 from ARTIOCLIENT1 — must park (off-ladder, no fills yet)
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(aonId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("100").price("100")
                .execInst("G")
                .build(), aonId);
        // The only event so far is the New ack — no fills.
        FixView ack = artioOrderEntryClient.awaitExecReport(aonId, TIMEOUT);
        assertThat(ack).isNew();

        // Top up contra: 60 more lots. AON facility re-evaluation should now
        // fire and fully fill the 100-lot AON in one sweep. The engine emits a
        // fill event per resting OrderEntry consumed, so the AON receives two
        // ExecType=F messages (40 + 60); the second one is terminal with
        // LeavesQty=0 and CumQty=100.
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(topUpAskId).symbol("AAPL")
                .side('2').orderType('2').timeInForce('0')
                .quantity("60").price("100")
                .build(), topUpAskId);

        FixView terminal = awaitTerminalFill(artioOrderEntryClient, aonId);
        assertThat(terminal)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"));
    }

    /// AON-DAY against sufficient liquidity at submission fills immediately —
    /// the facility is never engaged.
    @Test
    @DisplayName("aon day sufficient liquidity fills on submission")
    void aonDaySufficientLiquidityFillsOnSubmission() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String askId = uniqueClOrdId();
        String aonId = uniqueClOrdId();

        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(askId).symbol("AAPL")
                .side('2').orderType('2').timeInForce('0')
                .quantity("100").price("100")
                .build(), askId);
        client2.awaitExecReport(askId, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(aonId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("100").price("100")
                .execInst("G")
                .build(), aonId);

        FixView fill = artioOrderEntryClient.awaitExecReportWithType(aonId, 'F', TIMEOUT);
        assertThat(fill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"));
    }

    /// AON-IOC against partial liquidity cancels immediately — it cannot rest
    /// in the facility (IOC by definition rejects on residual).
    @Test
    @DisplayName("aon ioc partial liquidity cancels")
    void aonIocPartialLiquidityCancels() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String askId = uniqueClOrdId();
        String aonIocId = uniqueClOrdId();

        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(askId).symbol("AAPL")
                .side('2').orderType('2').timeInForce('0')
                .quantity("40").price("100")
                .build(), askId);
        client2.awaitExecReport(askId, TIMEOUT);

        // AON-IOC BUY 100 @ 100 — only 40 lots available → reject.
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(aonIocId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('3') /* IOC */
                .quantity("100").price("100")
                .execInst("G")
                .build(), aonIocId);

        // FOK-style reject — terminal cancel for the AON-IOC aggressor, no fills.
        FixView cancelled = artioOrderEntryClient.awaitExecReportWithType(aonIocId, '4', TIMEOUT);
        assertThat(cancelled).hasExecType('4');
    }

    private static String uniqueClOrdId() {
        return "AON-" + UUID.randomUUID().toString().substring(0, 12);
    }

    /// Polls ExecType=F reports for `clOrdId` until one carries `LeavesQty=0`
    /// (the terminal fill in a multi-event sweep) or the timeout fires.
    private static FixView awaitTerminalFill(final ArtioFixTestClient client, final String clOrdId) {
        long deadline = System.currentTimeMillis() + TIMEOUT.toMillis();
        FixView last = null;
        while (System.currentTimeMillis() < deadline) {
            Duration remaining = Duration.ofMillis(
                    Math.max(1, deadline - System.currentTimeMillis()));
            FixView msg;
            try {
                msg = client.awaitExecReportWithType(clOrdId, 'F', remaining);
            } catch (final RuntimeException noMore) {
                break;
            }
            last = msg;
            if (msg.isSetField(FixTags.LEAVES_QTY)
                    && new BigDecimal(msg.getString(FixTags.LEAVES_QTY)).compareTo(BigDecimal.ZERO) == 0) {
                return msg;
            }
        }
        if (last == null) {
            throw new AssertionError(
                    "No ExecType=F received for ClOrdID=" + clOrdId + " within " + TIMEOUT);
        }
        throw new AssertionError(
                "No terminal ExecType=F (LeavesQty=0) for ClOrdID=" + clOrdId
                        + " within " + TIMEOUT + " — last seen: " + last);
    }
}
