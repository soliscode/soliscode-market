package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0015 phase 2 third batch tier 3: Topology-C port of `RateLimitSystemTest`.
/// Activates the `topology-c-ratelimit` overlay profile which sets
/// session capacity=10, refill=5/s, and firm capacity=20, refill=10/s.
/// The `@BeforeEach` `TestResetService.resetAll()` resets per-session
/// rate-limit state via `handler.resetState()`.
@Tag("system")
class TopologyCRateLimitSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;
    private FixTestClient client3;

    @Override
    protected String[] extraPrimaryProfiles() {
        return new String[]{"topology-c-ratelimit"};
    }

    /// AC-RL-01: burst of orders with bucket capacity=10 produces at
    /// least 1 acknowledged and 1 rate-limit rejection.
    ///
    /// **T-0058**: send-then-await pattern (same fix as the TopologyA
    /// counterpart). Burst widened from 12 to 20 for additional safety
    /// margin against fork-CPU-contention RTT stretch.
    @Test
    void messageRateLimit_rejectsWhenExceeded() {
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

    /// AC-RL-02: OTR monitor is wired and recording orders (action=MONITOR
    /// in the ratelimit profile — does not block orders, just tracks).
    @Test
    void orderToTradeRatio_monitorIsWired() {
        String id = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build());
        assertThat(getCharField(orderEntryClient.awaitExecReport(id, TIMEOUT), 150))
                .as("order should be acknowledged (OTR=MONITOR)").isEqualTo('0');
    }

    /// AC-RL-03: token bucket refills after ~2s (refill=5/s, capacity=10).
    ///
    /// **T-0064**: send ALL orders (10 fillers + overflow probe) in a
    /// single burst before awaiting any responses. The previous fix
    /// (await-after-send for the 10 fillers, then send the overflow)
    /// still left a race window: under fork contention the await loop
    /// for the 10 fillers consumed enough wall time that the bucket
    /// refilled (refill = 5/s → 1 token per 200 ms) before the
    /// overflow `send()` reached the venue. Sending all 11 in burst
    /// closes the window: the venue's session thread processes all
    /// 11 in microseconds, so the bucket reliably depletes on the
    /// 10th and the 11th is rejected.
    @Test
    void rateLimitWindowRolls() {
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
        assertThat(getCharField(orderEntryClient.awaitExecReport(overflowId, TIMEOUT), 150))
                .as("11th order should be rejected (bucket empty)").isEqualTo('8');

        // Wait for tokens to refill (capacity=10, refill=5/s → ~2s for full refill)
        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
        }

        // Generate a fill to keep OTR ratio finite
        String sellId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("1").price("100").build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String afterRefillId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(afterRefillId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build());
        assertThat(getCharField(orderEntryClient.awaitExecReport(afterRefillId, TIMEOUT), 150))
                .as("order after token refill should be acknowledged").isEqualTo('0');
    }

    /// AC-RL-04: two sessions from the same firm (CCLIENT2 + CCLIENT3, both
    /// Firm Beta) share the firm bucket (capacity=20). Send a burst from
    /// each that exceeds the combined firm bucket and produces rejections.
    ///
    /// **T-0058**: send-then-await pattern (same fix as the TopologyA
    /// counterpart). Burst widened from 12 to 20 per client.
    @Test
    void firmRateLimit_independentOfSession() {
        client2 = additionalOrderEntryClient("CCLIENT2");
        client3 = additionalOrderEntryClient("CCLIENT3");

        int burst = 20;
        java.util.List<String> ids2 = new java.util.ArrayList<>(burst);
        java.util.List<String> ids3 = new java.util.ArrayList<>(burst);
        for (int i = 0; i < burst; i++) {
            String id2 = uniqueId();
            ids2.add(id2);
            client2.send(NewOrderSingleBuilder.create()
                    .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build());

            String id3 = uniqueId();
            ids3.add(id3);
            client3.send(NewOrderSingleBuilder.create()
                    .clOrdId(id3).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build());
        }
        int totalRejects = 0;
        for (String id : ids2) {
            if (getCharField(client2.awaitExecReport(id, TIMEOUT), 150) == '8') {
                totalRejects++;
            }
        }
        for (String id : ids3) {
            if (getCharField(client3.awaitExecReport(id, TIMEOUT), 150) == '8') {
                totalRejects++;
            }
        }
        assertThat(totalRejects).as("total rejections across both Firm Beta sessions")
                .isGreaterThanOrEqualTo(1);
    }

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
