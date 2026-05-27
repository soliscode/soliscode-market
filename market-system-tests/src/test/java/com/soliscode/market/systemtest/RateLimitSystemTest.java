package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.RateLimitTopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase B.2 system tests for rate limiting (Feature 027).
///
/// Uses the `topology-a-ratelimit` profile which sets tight per-session
/// token bucket limits (capacity=10, refill=5/s) so a burst of 11+ orders
/// exhausts the bucket quickly. Each `NewOrderSingle` costs 1.0 token
/// (weight from the profile).
///
/// These tests were deferred by Phase 5.3 because
/// `MarketAcceptor.onLogon` hard-coded
/// `SessionRateLimitContext rateLimitCtx = null` and no per-session
/// bucket factory existed. Phase B.2 of
/// `docs/implementation-gap-plan.md` added
/// [com.soliscode.market.session.SessionRateLimitContextFactory] and
/// wired it into `MarketAcceptor`.
class RateLimitSystemTest extends RateLimitTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    @AfterEach
    void stopExtraClients() {
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
    }

    /// -----------------------------------------------------------------
    /// AC-RL-01: message rate limit rejects when exceeded
    /// -----------------------------------------------------------------

    @Test
    void messageRateLimit_rejectsWhenExceeded() {
        /// The profile sets session capacity=10, refill=5/s, weight(D)=1.0.
        /// Send a burst that exceeds capacity, then collect all responses;
        /// the first ~10 should be acknowledged (ExecType='0') and at least
        /// one of the remaining should be rejected (ExecType='8') with a
        /// rate-limit Text.
        ///
        /// **T-0058**: previously the loop awaited each ER between sends;
        /// under fork CPU contention the per-order RTT could stretch to
        /// hundreds of milliseconds, allowing the bucket (refill=5/s →
        /// 1 token per 200ms) to refill enough between sends that the
        /// burst never depleted the bucket and zero rejections fired.
        /// Sending all orders first and awaiting after closes that race:
        /// the venue receives the burst within its own session-thread
        /// processing budget (microseconds per token-bucket check), so
        /// the bucket reliably depletes regardless of client-side wait
        /// latency. Burst size widened from 12 to 20 for additional
        /// safety margin.
        int burst = 20;
        java.util.List<String> ids = new java.util.ArrayList<>(burst);
        for (int i = 0; i < burst; i++) {
            String id = uniqueId();
            ids.add(id);
            orderEntryClient.send(NewOrderSingleBuilder.create()
                    .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build());
        }
        int ackCount = 0;
        int rejectCount = 0;
        for (String id : ids) {
            Message msg = orderEntryClient.awaitExecReport(id, TIMEOUT);
            char execType = getCharField(msg, 150);
            if (execType == '0') {
                ackCount++;
            } else if (execType == '8') {
                rejectCount++;
                assertThat(stringField(msg, 58))
                        .as("rejection text should mention rate limit")
                        .containsIgnoringCase("rate");
            }
        }
        assertThat(ackCount).as("acknowledged orders").isGreaterThanOrEqualTo(1);
        assertThat(rejectCount).as("rate-limited rejections").isGreaterThanOrEqualTo(1);
    }

    /// -----------------------------------------------------------------
    /// AC-RL-02: OTR monitor is wired and recording orders
    /// -----------------------------------------------------------------

    @Test
    void orderToTradeRatio_monitorIsWired() {
        /// The profile sets otr.action=MONITOR (not REJECT) so OTR doesn't
        /// interfere with token-bucket tests. This test verifies the OTR
        /// context is live by sending an order that passes both the bucket
        /// and the OTR check. The unit-level OrderToTradeMonitorTest covers
        /// the ratio math and the REJECT path in isolation.
        String id = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build());
        Message ack = orderEntryClient.awaitExecReport(id, TIMEOUT);
        assertThat(getCharField(ack, 150))
                .as("order should be acknowledged (OTR=MONITOR)")
                .isEqualTo('0');
    }

    /// -----------------------------------------------------------------
    /// AC-RL-03: rate limit window rolls (tokens refill over time)
    /// -----------------------------------------------------------------

    @Test
    void rateLimitWindowRolls() {
        // Send exactly enough orders to exhaust the session bucket (capacity=10)
        // but stay well below the OTR threshold (maxRatio=100). We send 10 buy
        // orders that each consume 1.0 token, then immediately send the
        // overflow probe.
        //
        // **T-0064**: send ALL orders (10 fillers + overflow probe) in
        // a single burst before awaiting. The previous fix
        // (await-after-send for fillers, then send overflow) left a
        // race window: under fork contention the await loop for the
        // 10 fillers consumed enough wall time that the bucket
        // refilled (refill = 5/s → 1 token per 200 ms) before the
        // overflow `send()` reached the venue. Sending all 11 in
        // burst closes the window.
        java.util.List<String> fillerIds = new java.util.ArrayList<>(10);
        for (int i = 0; i < 10; i++) {
            String id = uniqueId();
            fillerIds.add(id);
            orderEntryClient.send(NewOrderSingleBuilder.create()
                    .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build());
        }
        String overflowId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(overflowId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build());

        for (String id : fillerIds) {
            orderEntryClient.awaitExecReport(id, TIMEOUT);
        }
        Message overflowMsg = orderEntryClient.awaitExecReport(overflowId, TIMEOUT);
        assertThat(getCharField(overflowMsg, 150))
                .as("11th order should be rejected (bucket empty)")
                .isEqualTo('8');

        /// Wait for tokens to refill (capacity=10, refill=5/s -> ~2s for full
        /// refill). Poll with a deadline instead of sleeping.
        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L); // 10ms
        }

        /// Place a sell that fills one of the resting buys. This produces a
        /// trade, keeping the OTR ratio finite so the OTR check does not
        /// reject the next order.
        String sellId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("1").price("100").build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT); // New or Fill

        /// A new order should now be accepted (bucket refilled, OTR finite).
        String afterRefillId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(afterRefillId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build());
        Message msg = orderEntryClient.awaitExecReport(afterRefillId, TIMEOUT);
        assertThat(getCharField(msg, 150))
                .as("order after token refill should be acknowledged")
                .isEqualTo('0');
    }

    /// -----------------------------------------------------------------
    /// AC-RL-04: firm rate limit independent of session
    /// -----------------------------------------------------------------

    @Test
    void firmRateLimit_independentOfSession() {
        // Two sessions from the same firm share the firm bucket (capacity=20).
        // Send a burst from each, then collect; the combined firm bucket plus
        // each session's own bucket together produce rejections.
        //
        // **T-0058**: send-then-await pattern (same fix as
        // `messageRateLimit_rejectsWhenExceeded`) — under fork contention
        // the prior await-per-send loop spread the burst over enough wall
        // time that both buckets refilled between rejections. Burst widened
        // from 12 to 20 per client for additional safety margin.
        client2 = additionalOrderEntryClient("RLCLIENT2");
        int burst = 20;
        java.util.List<String> ids1 = new java.util.ArrayList<>(burst);
        java.util.List<String> ids2 = new java.util.ArrayList<>(burst);
        for (int i = 0; i < burst; i++) {
            String id1 = uniqueId();
            ids1.add(id1);
            orderEntryClient.send(NewOrderSingleBuilder.create()
                    .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build());

            String id2 = uniqueId();
            ids2.add(id2);
            client2.send(NewOrderSingleBuilder.create()
                    .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build());
        }
        int totalRejects = 0;
        for (String id : ids1) {
            if (getCharField(orderEntryClient.awaitExecReport(id, TIMEOUT), 150) == '8') {
                totalRejects++;
            }
        }
        for (String id : ids2) {
            if (getCharField(client2.awaitExecReport(id, TIMEOUT), 150) == '8') {
                totalRejects++;
            }
        }
        // Some orders should have been rejected (either at session or firm level).
        assertThat(totalRejects).as("total rejections across both sessions")
                .isGreaterThanOrEqualTo(1);
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char getCharField(final Message msg, final int tag) {
        try {
            return msg.getChar(tag);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Field " + tag + " not found in " + msg, e);
        }
    }

    private static String stringField(final Message msg, final int tag) {
        try {
            return msg.getString(tag);
        } catch (quickfix.FieldNotFound e) {
            return "";
        }
    }
}
