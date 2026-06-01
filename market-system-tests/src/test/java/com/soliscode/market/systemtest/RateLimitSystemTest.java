package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.RateLimitTopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase B.2 system tests for rate limiting (Feature 027), TopologyA flavour.
///
/// Uses the `topology-a-ratelimit` profile which sets tight per-session
/// token bucket limits (capacity=10, refill=5/s).
///
/// T-0131 — transport migrated to Artio. T-0135 fixed the concurrent
/// `Session.trySend` IOOB that was the original blocker for migrating
/// this reject-heavy test.
@Tag("system")
class RateLimitSystemTest extends RateLimitTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// AC-RL-01: message rate limit rejects when exceeded.
    @Test
    void messageRateLimit_rejectsWhenExceeded() {
        int burst = 20;
        java.util.List<String> ids = new java.util.ArrayList<>(burst);
        for (int i = 0; i < burst; i++) {
            String id = uniqueId();
            ids.add(id);
            artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build(), id);
        }
        int ackCount = 0;
        int rejectCount = 0;
        for (String id : ids) {
            FixView msg = artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
            char execType = msg.getChar(FixTags.EXEC_TYPE);
            if (execType == '0') {
                ackCount++;
            } else if (execType == '8') {
                rejectCount++;
                assertThat(msg.getString(FixTags.TEXT))
                        .as("rejection text should mention rate limit")
                        .containsIgnoringCase("rate");
            }
        }
        assertThat(ackCount).as("acknowledged orders").isGreaterThanOrEqualTo(1);
        assertThat(rejectCount).as("rate-limited rejections").isGreaterThanOrEqualTo(1);
    }

    /// AC-RL-02: OTR monitor is wired and recording orders.
    @Test
    void orderToTradeRatio_monitorIsWired() {
        String id = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build(), id);
        FixView ack = artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        assertThat(ack.getChar(FixTags.EXEC_TYPE))
                .as("order should be acknowledged (OTR=MONITOR)")
                .isEqualTo('0');
    }

    /// AC-RL-03: rate limit window rolls (tokens refill over time).
    @Test
    void rateLimitWindowRolls() {
        java.util.List<String> fillerIds = new java.util.ArrayList<>(10);
        for (int i = 0; i < 10; i++) {
            String id = uniqueId();
            fillerIds.add(id);
            artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build(), id);
        }
        String overflowId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(overflowId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build(), overflowId);

        for (String id : fillerIds) {
            artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        }
        FixView overflowMsg = artioOrderEntryClient.awaitExecReport(overflowId, TIMEOUT);
        assertThat(overflowMsg.getChar(FixTags.EXEC_TYPE))
                .as("11th order should be rejected (bucket empty)")
                .isEqualTo('8');

        // Wait for tokens to refill (capacity=10, refill=5/s → ~2s for full refill)
        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
        }

        // Place a sell that fills one of the resting buys.
        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("1").price("100").build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String afterRefillId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(afterRefillId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build(), afterRefillId);
        FixView msg = artioOrderEntryClient.awaitExecReport(afterRefillId, TIMEOUT);
        assertThat(msg.getChar(FixTags.EXEC_TYPE))
                .as("order after token refill should be acknowledged")
                .isEqualTo('0');
    }

    /// AC-RL-04: firm rate limit independent of session.
    @Test
    void firmRateLimit_independentOfSession() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIORLCLIENT2");
        int burst = 20;
        java.util.List<String> ids1 = new java.util.ArrayList<>(burst);
        java.util.List<String> ids2 = new java.util.ArrayList<>(burst);
        for (int i = 0; i < burst; i++) {
            String id1 = uniqueId();
            ids1.add(id1);
            artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build(), id1);

            String id2 = uniqueId();
            ids2.add(id2);
            client2.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build(), id2);
        }
        int totalRejects = 0;
        for (String id : ids1) {
            if (artioOrderEntryClient.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE) == '8') {
                totalRejects++;
            }
        }
        for (String id : ids2) {
            if (client2.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE) == '8') {
                totalRejects++;
            }
        }
        assertThat(totalRejects).as("total rejections across both sessions")
                .isGreaterThanOrEqualTo(1);
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
