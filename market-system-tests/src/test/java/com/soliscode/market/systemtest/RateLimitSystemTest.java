package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.session.RateLimitKeys;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase B.2 system tests for rate limiting (Feature 027), TopologyA flavour.
///
/// T-0159 (Fix B): migrated off the retired boot-time `topology-a-ratelimit`
/// profile. The test now runs against the **shared `topology-a` context** —
/// rate limiting is enabled venue-wide with effectively-unlimited caps
/// (transparent to every other topology-a test) — and tightens the
/// session/firm caps to the test values (session capacity=10 refill=5/s,
/// firm capacity=20 refill=10/s) **at runtime** through the admin
/// typed-config path (Feature 039) in `@BeforeEach`. `TestResetService
/// .resetAll()` (run by the superclass `@BeforeEach`, which executes first)
/// reverts the overrides to the booted caps and hands every token bucket a
/// pristine fill, so each test method starts deterministically.
///
/// T-0131 — transport migrated to Artio. T-0135 fixed the concurrent
/// `Session.trySend` IOOB that was the original blocker for migrating
/// this reject-heavy test.
@Tag("system")
class RateLimitSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:ratelimit");

    /// Tightens the rate-limit caps for this test method. Runs AFTER the
    /// superclass `@BeforeEach` (`ensureClients`, which calls
    /// `resetAll()` and reverts any prior override), so the venue starts
    /// each method at the unlimited boot caps and we narrow them here.
    @BeforeEach
    void tightenRateLimits(final @Autowired SystemConfigService systemConfigService,
                           final @Autowired RateLimitKeys rateLimitKeys) throws Exception {
        setCap(systemConfigService, rateLimitKeys.sessionCapacity(), 10);
        setCap(systemConfigService, rateLimitKeys.sessionRefillPerSecond(), 5);
        setCap(systemConfigService, rateLimitKeys.firmCapacity(), 20);
        setCap(systemConfigService, rateLimitKeys.firmRefillPerSecond(), 10);
    }

    private static void setCap(final SystemConfigService svc,
                               final ConfigKey<Integer> key, final int value) throws Exception {
        svc.set(key, value, ADMIN, "RateLimitSystemTest tighten " + key.name())
                .get(5, TimeUnit.SECONDS);
    }

    /// AC-RL-01: message rate limit rejects when exceeded.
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

    /// AC-RL-02: OTR monitor is wired and recording orders.
    @Test
    @DisplayName("order to trade ratio monitor is wired")
    void orderToTradeRatioMonitorIsWired() {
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

        for (final String id : fillerIds) {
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

    /// AC-RL-04: firm rate limit independent of session. Two order-entry
    /// sessions on Firm Beta share the firm-level token bucket.
    @Test
    @DisplayName("firm rate limit independent of session")
    void firmRateLimitIndependentOfSession() {
        ArtioFixTestClient client1 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2B");
        int burst = 20;
        java.util.List<String> ids1 = new java.util.ArrayList<>(burst);
        java.util.List<String> ids2 = new java.util.ArrayList<>(burst);
        for (int i = 0; i < burst; i++) {
            String id1 = uniqueId();
            ids1.add(id1);
            client1.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build(), id1);

            String id2 = uniqueId();
            ids2.add(id2);
            client2.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                    .quantity("1").price("100").build(), id2);
        }
        int totalRejects = 0;
        for (final String id : ids1) {
            if (client1.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE) == '8') {
                totalRejects++;
            }
        }
        for (final String id : ids2) {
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
