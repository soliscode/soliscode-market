package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code CancelOnDisconnectSystemTest}.
///
/// COD clients (CODCLIENT, CODCLIENT1, CODCLIENT2) are created as fresh
/// non-cached instances via {@link #freshOrderEntryClient} so they can be
/// safely stopped. Unlike {@link #additionalOrderEntryClient}, fresh clients
/// are not kept in the JVM-wide cache.
///
/// Book-state verification uses the incremental market-data path
/// (subscribeIncremental + awaitSnapshotWith / awaitIncremental) because the
/// relay only dispatches 35=W snapshots for the first book change after reset,
/// and 35=X deltas for subsequent changes.
///
/// Unique symbols per test (TSLA / CSCO / DELL) avoid cross-test book pollution
/// through the relay's per-symbol DepthCache.
@Tag("system")
class TopologyCCancelOnDisconnectSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient codClient;
    private FixTestClient codClient2;

    @AfterEach
    void cleanupAdditionalClients() {
        if (codClient != null) {
            codClient.stop();
            codClient = null;
        }
        if (codClient2 != null) {
            codClient2.stop();
            codClient2 = null;
        }
    }

    /// ST-027: CODCLIENT submits a resting buy. Verify it appears in market data.
    /// Simulate an unclean disconnect. Await an incremental market-data update
    /// confirming the order was cancelled (CoD fired).
    @Test
    void uncleanDisconnectCancelsRestingOrders() {
        marketDataClient.subscribeIncremental("TSLA");
        marketDataClient.awaitSnapshot("TSLA", TIMEOUT); // drain initial empty baseline

        codClient = freshOrderEntryClient("CODCLIENT");

        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        codClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("TSLA").side('1').orderType('2')
                .quantity("100").price("90").build());
        codClient.awaitExecReport(clOrdId, TIMEOUT);

        // 1st book change: relay sends 35=X incremental (not 35=W) for incremental subscribers.
        marketDataClient.awaitIncremental("TSLA", TIMEOUT);

        // Simulate unclean disconnect (no Logout sent).
        codClient.simulateDisconnect();
        codClient = null;

        // 2nd book change → 35=X incremental showing the cancel (CoD fired).
        Message inc = marketDataClient.awaitIncremental("TSLA", TIMEOUT);
        assertThat(inc).as("book update after CoD disconnect must arrive").isNotNull();
    }

    /// ST-026: CODCLIENT2 submits resting orders, sends a clean Logout.
    /// Orders are cancelled (verified via market-data incrementals).
    @Test
    void cleanLogoutCancelsRestingOrders() {
        marketDataClient.subscribeIncremental("CSCO");
        marketDataClient.awaitSnapshot("CSCO", TIMEOUT); // drain initial empty baseline

        codClient = freshOrderEntryClient("CODCLIENT2");

        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);

        codClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("CSCO").side('1').orderType('2')
                .quantity("100").price("88").build());
        codClient.awaitExecReport(id1, TIMEOUT);

        // 1st change: relay sends 35=X incremental for incremental subscribers.
        marketDataClient.awaitIncremental("CSCO", TIMEOUT);

        codClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("CSCO").side('1').orderType('2')
                .quantity("200").price("87").build());
        codClient.awaitExecReport(id2, TIMEOUT);

        // 2nd change (add 2nd bid) → 35=X incremental; drain it to clear the queue.
        marketDataClient.awaitIncremental("CSCO", TIMEOUT);

        // Graceful logout (clean disconnect triggers CoD).
        codClient.stop();
        codClient = null;

        // The relay may batch both cancel deltas into one 35=X or send two — either way
        // at least one incremental must arrive confirming CoD fired.
        Message inc1 = marketDataClient.awaitIncremental("CSCO", TIMEOUT);
        assertThat(inc1).as("cancel incremental must arrive after CoD logout").isNotNull();
    }

    /// ST-218: Disconnecting one session does not cancel another session's orders.
    /// CODCLIENT1 and CODCLIENT2 each submit a resting buy. Disconnect CODCLIENT1.
    /// CODCLIENT2's order should survive, confirmed by a successful cancel request.
    @Test
    void disconnectDoesNotCancelOtherSessionOrders() {
        marketDataClient.subscribeIncremental("DELL");
        marketDataClient.awaitSnapshot("DELL", TIMEOUT); // drain initial empty baseline

        codClient = freshOrderEntryClient("CODCLIENT1");
        codClient2 = freshOrderEntryClient("CODCLIENT2");

        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);

        codClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("DELL").side('1').orderType('2')
                .quantity("100").price("99").build());
        codClient.awaitExecReport(id1, TIMEOUT);

        // 1st change: relay sends 35=X incremental for incremental subscribers.
        marketDataClient.awaitIncremental("DELL", TIMEOUT);

        codClient2.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("DELL").side('1').orderType('2')
                .quantity("100").price("98").build());
        codClient2.awaitExecReport(id2, TIMEOUT);

        // 2nd change (add CODCLIENT2's bid) → 35=X incremental; drain it.
        marketDataClient.awaitIncremental("DELL", TIMEOUT);

        // Disconnect CODCLIENT1 — its order at 99 should be cancelled.
        codClient.simulateDisconnect();
        codClient = null;

        // CODCLIENT1's cancel → 35=X incremental.
        Message inc = marketDataClient.awaitIncremental("DELL", TIMEOUT);
        assertThat(inc).as("CODCLIENT1 cancel incremental must arrive").isNotNull();

        // CODCLIENT2's order at 98 must still be live.
        // Verify by cancelling it from CODCLIENT2 itself — ExecType=4 confirms it was alive.
        String cancelId = UUID.randomUUID().toString().substring(0, 8);
        codClient2.send(com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(id2).symbol("DELL").side('1').build());
        Message cancelAck = codClient2.awaitExecReport(cancelId, TIMEOUT);
        assertThat(getCharField(cancelAck, 150))
                .as("CODCLIENT2's order must survive CODCLIENT1 disconnect (ExecType=4)")
                .isEqualTo('4');
    }

    private static char getCharField(final Message msg, final int tag) {
        try {
            return msg.getChar(tag);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Field " + tag + " not found in " + msg, e);
        }
    }
}
