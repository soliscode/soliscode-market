package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0044 — System tests for the matching-engine All-Or-None facility.
///
/// AON ('G') orders must rest off-ladder when contra liquidity is insufficient,
/// then fully fill in a single sweep when liquidity becomes available. AON-IOC
/// (and AON-MARKET) reject on partial. AON is enabled in the default Topology A
/// catalog via `application-features-full.yml`.
@Tag("system")
class AonRestingSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    @BeforeEach
    void resetState() {
        orderEntryClient.clearCaptured();
    }

    @AfterEach
    void stopAdditionalClients() {
        if (client2 != null) {
            client2.stop();
        }
    }

    /// AON-DAY against partial liquidity rests; subsequent contra liquidity
    /// of the remaining size lights it up and fills the full quantity in a
    /// single sweep, emitting one terminal ER `ExecType=F (Trade)` with
    /// `CumQty=100, LeavesQty=0`.
    @Test
    void aonDay_partialThenFullLiquidity_fillsCompletely() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String partialAskId = uniqueClOrdId();
        String aonId = uniqueClOrdId();
        String topUpAskId = uniqueClOrdId();

        // Resting sell from CLIENT2 — only 40 lots
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(partialAskId).symbol("AAPL")
                .side('2').orderType('2').timeInForce('0')
                .quantity("40").price("100")
                .build());
        client2.awaitExecReport(partialAskId, TIMEOUT);

        // AON BUY 100 @ 100 from CLIENT1 — must park (off-ladder, no fills yet)
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(aonId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("100").price("100")
                .execInst("G")
                .build());
        // The only event so far is the New ack — no fills.
        Message ack = orderEntryClient.awaitExecReport(aonId, TIMEOUT);
        assertThat(ack).isNew();

        // Top up contra: 60 more lots. AON facility re-evaluation should now
        // fire and fully fill the 100-lot AON in one sweep. The engine emits a
        // fill event per resting OrderEntry consumed, so the AON receives two
        // ExecType=F messages (40 + 60); the second one is terminal with
        // LeavesQty=0 and CumQty=100.
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(topUpAskId).symbol("AAPL")
                .side('2').orderType('2').timeInForce('0')
                .quantity("60").price("100")
                .build());

        Message terminal = awaitTerminalFill(orderEntryClient, aonId);
        assertThat(terminal)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"));
    }

    /// AON-DAY against sufficient liquidity at submission fills immediately —
    /// the facility is never engaged.
    @Test
    void aonDay_sufficientLiquidity_fillsOnSubmission() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String askId = uniqueClOrdId();
        String aonId = uniqueClOrdId();

        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(askId).symbol("AAPL")
                .side('2').orderType('2').timeInForce('0')
                .quantity("100").price("100")
                .build());
        client2.awaitExecReport(askId, TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(aonId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('0')
                .quantity("100").price("100")
                .execInst("G")
                .build());

        Message fill = orderEntryClient.awaitExecReportWithType(aonId, 'F', TIMEOUT);
        assertThat(fill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"));
    }

    /// AON-IOC against partial liquidity cancels immediately — it cannot rest
    /// in the facility (IOC by definition rejects on residual).
    @Test
    void aonIoc_partialLiquidity_cancels() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String askId = uniqueClOrdId();
        String aonIocId = uniqueClOrdId();

        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(askId).symbol("AAPL")
                .side('2').orderType('2').timeInForce('0')
                .quantity("40").price("100")
                .build());
        client2.awaitExecReport(askId, TIMEOUT);

        // AON-IOC BUY 100 @ 100 — only 40 lots available → reject.
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(aonIocId).symbol("AAPL")
                .side('1').orderType('2').timeInForce('3') /* IOC */
                .quantity("100").price("100")
                .execInst("G")
                .build());

        // FOK-style reject — terminal cancel for the AON-IOC aggressor, no fills.
        Message cancelled = orderEntryClient.awaitExecReportWithType(aonIocId, '4', TIMEOUT);
        assertThat(cancelled).hasExecType('4');
    }

    private static String uniqueClOrdId() {
        return "AON-" + UUID.randomUUID().toString().substring(0, 12);
    }

    /// Polls ExecType=F reports for `clOrdId` until one carries `LeavesQty=0`
    /// (the terminal fill in a multi-event sweep) or the timeout fires.
    private static Message awaitTerminalFill(final FixTestClient client, final String clOrdId) {
        long deadline = System.currentTimeMillis() + TIMEOUT.toMillis();
        Message last = null;
        while (System.currentTimeMillis() < deadline) {
            Duration remaining = Duration.ofMillis(
                    Math.max(1, deadline - System.currentTimeMillis()));
            Message msg;
            try {
                msg = client.awaitExecReportWithType(clOrdId, 'F', remaining);
            } catch (AssertionError noMore) {
                break;
            }
            last = msg;
            try {
                if (msg.isSetField(quickfix.field.LeavesQty.FIELD)
                        && msg.getDecimal(quickfix.field.LeavesQty.FIELD)
                                .compareTo(BigDecimal.ZERO) == 0) {
                    return msg;
                }
            } catch (quickfix.FieldNotFound ignored) {
                // fall through; keep polling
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
