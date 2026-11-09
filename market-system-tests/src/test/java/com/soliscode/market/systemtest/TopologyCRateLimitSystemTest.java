package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0015 phase 2 third batch tier 3: Topology-C port of `RateLimitSystemTest`.
/// Activates the `topology-c-ratelimit` overlay profile which sets
/// session capacity=10, refill=5/s, and firm capacity=20, refill=10/s.
///
/// T-0131 — transport migrated to Artio.
/// T-0135 — unblocked once `Session.trySend` was serialised across the
/// FixLibrary poll thread + `ArtioOutboundEventPoller` thread (the
/// burst-of-20 reject/ack interleave was the original IOOB trigger).
@Tag("system")
class TopologyCRateLimitSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Override
    protected String[] extraPrimaryProfiles() {
        return new String[]{"topology-c-ratelimit"};
    }

    /// AC-RL-01: burst of orders with bucket capacity=10 produces at
    /// least 1 acknowledged and 1 rate-limit rejection.
    @Test
    @DisplayName("message rate limit rejects when exceeded")
    void messageRateLimitRejectsWhenExceeded() {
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
        for (final String id : ids) {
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

    /// AC-RL-02: OTR monitor is wired and recording orders (action=MONITOR
    /// in the ratelimit profile — does not block orders, just tracks).
    @Test
    @DisplayName("order to trade ratio monitor is wired")
    void orderToTradeRatioMonitorIsWired() {
        String id = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build(), id);
        FixView msg = artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        assertThat(msg.getChar(FixTags.EXEC_TYPE))
                .as("order should be acknowledged (OTR=MONITOR)").isEqualTo('0');
    }

    /// AC-RL-03: token bucket refills after ~2s (refill=5/s, capacity=10).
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

        for (final String id : fillerIds) {
            artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        }
        assertThat(artioOrderEntryClient.awaitExecReport(overflowId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .as("11th order should be rejected (bucket empty)").isEqualTo('8');

        // Wait for tokens to refill (capacity=10, refill=5/s → ~2s for full refill)
        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
        }

        // Generate a fill to keep OTR ratio finite
        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("1").price("100").build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        String afterRefillId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(afterRefillId).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("100").build(), afterRefillId);
        assertThat(artioOrderEntryClient.awaitExecReport(afterRefillId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .as("order after token refill should be acknowledged").isEqualTo('0');
    }

    /// AC-RL-04: two sessions from the same firm (CCLIENT2 + CCLIENT3, both
    /// Firm Beta) share the firm bucket (capacity=20). Send a burst from
    /// each that exceeds the combined firm bucket and produces rejections.
    @Test
    @DisplayName("firm rate limit independent of session")
    void firmRateLimitIndependentOfSession() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        ArtioFixTestClient client3 = additionalArtioOrderEntryClient("ARTIOCCLIENT3");

        int burst = 20;
        java.util.List<String> ids2 = new java.util.ArrayList<>(burst);
        java.util.List<String> ids3 = new java.util.ArrayList<>(burst);
        for (int i = 0; i < burst; i++) {
            String id2 = uniqueId();
            ids2.add(id2);
            client2.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build(), id2);

            String id3 = uniqueId();
            ids3.add(id3);
            client3.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id3).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build(), id3);
        }
        int totalRejects = 0;
        for (final String id : ids2) {
            if (client2.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE) == '8') {
                totalRejects++;
            }
        }
        for (final String id : ids3) {
            if (client3.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE) == '8') {
                totalRejects++;
            }
        }
        assertThat(totalRejects).as("total rejections across both Firm Beta sessions")
                .isGreaterThanOrEqualTo(1);
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
