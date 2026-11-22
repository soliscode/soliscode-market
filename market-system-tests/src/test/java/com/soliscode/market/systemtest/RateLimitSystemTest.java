/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.RateLimitAction;
import com.soliscode.market.session.RateLimitKeys;
import com.soliscode.market.session.SessionOverrideField;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 027 system tests for the message-rate throttle, Topology A (T-0375).
///
/// The shared `topology-a` context boots with the throttle off (Rule RL-11) and effectively
/// unlimited caps, so it is transparent to every other test. Each test here switches it on and
/// tightens it at runtime through the typed-config path (Feature 039, Rule RL-19): the venue
/// defaults, and the per-session overrides of `ARTIOCLIENT2` (Firm Beta). `TestResetService
/// .resetAll()`, run by the superclass `@BeforeEach`, reverts every key and resets each session's
/// throttle state.
@Tag("system")
class RateLimitSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration NO_REPLY = Duration.ofMillis(1500);
    private static final String OTHER = "ARTIOCLIENT2";
    private static final int BETA = 2;
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:ratelimit");

    @Autowired
    private SystemConfigService config;
    @Autowired
    private RateLimitKeys keys;
    @Autowired
    private KillSwitchRegistry killSwitch;
    @Autowired
    private OrderContextStore orderContexts;

    /// AC-RL-64: the venue booted with the switch off; every test switches it on at runtime, with
    /// a bucket of 10 refilling at 5 a second.
    @BeforeEach
    void switchOnAndTighten() throws Exception {
        set(keys.enabled(), true);
        set(keys.sessionCapacity(), 10);
        set(keys.sessionRefillPerSecond(), 5);
    }

    @Test
    @DisplayName("AC-RL-02/67: a burst over capacity is rejected with ExecutionReports, no throttle extension field")
    void burstIsRejected() {
        List<String> ids = burst(artioOrderEntryClient, 20, "100");
        int acks = 0;
        int rejects = 0;
        for (final String id : ids) {
            FixView msg = artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
            char execType = msg.getChar(FixTags.EXEC_TYPE);
            if (execType == '0') {
                acks++;
            } else if (execType == '8') {
                rejects++;
                assertThat(msg.msgType()).isEqualTo("8");
                assertThat(msg.getString(FixTags.TEXT)).isEqualTo("Rate limit exceeded: session message rate");
                assertThat(msg.isSetField(1609)).as("no ThrottleStatus on a FIX 4.4 session").isFalse();
            }
        }
        assertThat(acks).isGreaterThanOrEqualTo(10);
        assertThat(rejects).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("AC-RL-03: the bucket refills and a rejected session can send again")
    void refills() {
        for (final String id : burst(artioOrderEntryClient, 11, "100")) {
            artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        }
        pause(Duration.ofMillis(600));
        String id = send(artioOrderEntryClient, "100");
        assertThat(artioOrderEntryClient.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
    }

    @Test
    @DisplayName("AC-RL-39/64: switched off at runtime, a burst far beyond capacity is accepted; on again, it is not")
    void switchOff() throws Exception {
        set(keys.sessionCapacity(), 1);
        set(keys.enabled(), false);
        for (final String id : burst(artioOrderEntryClient, 8, "100")) {
            assertThat(artioOrderEntryClient.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        }
        set(keys.enabled(), true);
        List<String> ids = burst(artioOrderEntryClient, 3, "100");
        assertThat(artioOrderEntryClient.awaitExecReport(ids.get(0), TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .as("a full bucket at the switch from off to on").isEqualTo('0');
        assertThat(artioOrderEntryClient.awaitExecReport(ids.get(2), TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('8');
    }

    @Test
    @DisplayName("AC-RL-45: action DROP sends nothing, and the session carries on without a sequence gap")
    void drop() throws Exception {
        ArtioFixTestClient other = additionalArtioOrderEntryClient(OTHER);
        override(SessionOverrideField.CAPACITY, "1");
        override(SessionOverrideField.REFILL_PER_SECOND, "1");
        override(SessionOverrideField.ACTION, RateLimitAction.DROP.name());
        String first = send(other, "100");
        String dropped = send(other, "100");
        assertThat(other.awaitExecReport(first, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        assertNoReport(other, dropped);
        pause(Duration.ofMillis(1200));
        String after = send(other, "100");
        assertThat(other.awaitExecReport(after, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        assertThat(orderContexts.isClOrdIdUsed(dropped)).as("never reached the order store").isFalse();
        assertThat(other.capturedMessages()).noneMatch(m -> "3".equals(m.msgType()) || "2".equals(m.msgType()));
    }

    @Test
    @DisplayName("AC-RL-46/49: action QUEUE: an order queued, a cancel for it behind it; both answered in order")
    void queueKeepsArrivalOrder() throws Exception {
        ArtioFixTestClient other = additionalArtioOrderEntryClient(OTHER);
        override(SessionOverrideField.CAPACITY, "1");
        override(SessionOverrideField.REFILL_PER_SECOND, "2");
        override(SessionOverrideField.ACTION, RateLimitAction.QUEUE.name());
        String first = send(other, "90");
        String queued = send(other, "90");
        String cancelId = uniqueId();
        other.send(ArtioOrderCancelRequestBuilder.create().origClOrdId(queued).clOrdId(cancelId).symbol("AAPL")
                .side('1').build(), cancelId);
        assertThat(other.awaitExecReport(first, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        // Both are released together when the bucket refills: the order is acknowledged, then
        // cancelled. The acknowledgement carries the order's own ClOrdID, though the cancel was
        // accepted before it (#378); the cancel's confirmation carries the cancel's, and the order's
        // as OrigClOrdID.
        FixView ack = other.awaitExecReport(queued, TIMEOUT);
        assertThat(ack.msgType()).isEqualTo("8");
        assertThat(ack.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        FixView cancelled = other.awaitExecReport(cancelId, TIMEOUT);
        assertThat(cancelled.msgType()).as("not a cancel of an unknown order (35=9)").isEqualTo("8");
        assertThat(cancelled.getChar(FixTags.EXEC_TYPE)).isEqualTo('4');
        assertThat(cancelled.getString(FixTags.ORIG_CL_ORD_ID)).isEqualTo(queued);
        List<FixView> captured = other.capturedMessages();
        assertThat(captured.indexOf(ack)).as("acknowledged before cancelled").isLessThan(captured.indexOf(cancelled));
    }

    @Test
    @DisplayName("AC-RL-49: action QUEUE: a replace of a queued order waits behind it, and replaces it")
    void queuedReplaceFollowsItsOrder() throws Exception {
        ArtioFixTestClient other = additionalArtioOrderEntryClient(OTHER);
        override(SessionOverrideField.CAPACITY, "1");
        override(SessionOverrideField.REFILL_PER_SECOND, "2");
        override(SessionOverrideField.ACTION, RateLimitAction.QUEUE.name());
        // the replace waits about a second (two tokens at 2 a second): past the default bound of 1 s
        override(SessionOverrideField.QUEUE_MAX_WAIT_MILLIS, "10000");
        String first = send(other, "90");
        String queued = send(other, "90");
        String replaceId = uniqueId();
        other.send(ArtioOrderCancelReplaceRequestBuilder.create().origClOrdId(queued).clOrdId(replaceId)
                .symbol("AAPL").side('1').orderType('2').quantity(new BigDecimal("2")).price(new BigDecimal("89"))
                .build(), replaceId);
        assertThat(other.awaitExecReport(first, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        // Released one after the other as the bucket refills (the replace weighs 1). The order's
        // acknowledgement carries its own ClOrdID however close the replace is behind it (#378).
        FixView ack = other.awaitExecReport(queued, TIMEOUT);
        assertThat(ack.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        FixView replaced = other.awaitExecReport(replaceId, TIMEOUT);
        assertThat(replaced.msgType()).isEqualTo("8");
        assertThat(replaced.getChar(FixTags.EXEC_TYPE)).isEqualTo('5');
        assertThat(replaced.getString(FixTags.ORIG_CL_ORD_ID)).isEqualTo(queued);
        assertThat(other.capturedMessages()).noneMatch(m -> "9".equals(m.msgType()));
    }

    @Test
    @DisplayName("AC-RL-51: a queued order is checked again at release: a kill switch engaged meanwhile rejects it")
    void releasedOrderIsCheckedAgain() throws Exception {
        ArtioFixTestClient other = additionalArtioOrderEntryClient(OTHER);
        override(SessionOverrideField.CAPACITY, "1");
        override(SessionOverrideField.REFILL_PER_SECOND, "1");
        override(SessionOverrideField.ACTION, RateLimitAction.QUEUE.name());
        override(SessionOverrideField.QUEUE_MAX_WAIT_MILLIS, "10000");
        String first = send(other, "90");
        String queued = send(other, "90");
        assertThat(other.awaitExecReport(first, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        killSwitch.blockFirm(BETA);
        FixView released = other.awaitExecReport(queued, TIMEOUT);
        assertThat(released.getChar(FixTags.EXEC_TYPE)).isEqualTo('8');
        assertThat(released.getString(FixTags.TEXT)).isEqualTo("Kill switch active: order entry blocked");
        killSwitch.unblockFirm(BETA);

        // Two orders with one ClOrdID, both queued: the second is found a duplicate at its release.
        String a = send(other, "90");
        other.send(ArtioNewOrderSingleBuilder.create().clOrdId(a).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("90").build(), a);
        List<FixView> both = other.awaitReports(a, 2, TIMEOUT);
        assertThat(both.get(0).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        assertThat(both.get(1).getString(FixTags.TEXT)).startsWith("Duplicate ClOrdID");
    }

    @Test
    @DisplayName("AC-RL-54/58/25: past the disconnection limit the session is told and logged out; its orders are "
            + "cancelled; it logs on again at once with a fresh bucket")
    void disconnection() throws Exception {
        ArtioFixTestClient other = additionalArtioOrderEntryClient(OTHER);
        String resting = send(other, "80");
        assertThat(other.awaitExecReport(resting, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        override(SessionOverrideField.CAPACITY, "1");
        override(SessionOverrideField.REFILL_PER_SECOND, "1");
        override(SessionOverrideField.DISCONNECT_ENABLED, "true");
        override(SessionOverrideField.DISCONNECT_MAX_THROTTLED, "2");
        // The first order's acknowledgement comes back from matching; the rejects and the Logout are
        // sent at once, so the burst follows the acknowledgement.
        String acked = send(other, "80");
        assertThat(other.awaitExecReport(acked, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        List<String> ids = new ArrayList<>(List.of(acked));
        artioMarketDataClient.subscribe("AAPL");
        artioMarketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        ids.addAll(burst(other, 3, "80"));
        assertThat(other.awaitExecReport(ids.get(1), TIMEOUT).getString(FixTags.TEXT))
                .isEqualTo("Rate limit exceeded: session message rate");
        assertThat(other.awaitExecReport(ids.get(2), TIMEOUT).getString(FixTags.TEXT))
                .isEqualTo("Rate limit exceeded: session message rate");
        assertThat(other.awaitExecReport(ids.get(3), TIMEOUT).getString(FixTags.TEXT))
                .isEqualTo("Rate limit exceeded: session message rate; session will be disconnected");
        FixView logout = other.awaitMessage("5", TIMEOUT);
        assertThat(logout.getString(FixTags.TEXT)).isEqualTo("Message rate limit exceeded: session disconnected");
        assertThat(artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT))
                .as("cancel-on-disconnect cancels the session's resting orders").isNotNull();

        other.stop();
        ArtioFixTestClient again = additionalArtioOrderEntryClient(OTHER);
        String fresh = send(again, "80");
        assertThat(again.awaitExecReport(fresh, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
    }

    @Test
    @DisplayName("AC-RL-53: queued messages are discarded without reply when the client logs out")
    void clientLogoutDiscardsQueue() throws Exception {
        ArtioFixTestClient other = additionalArtioOrderEntryClient(OTHER);
        override(SessionOverrideField.CAPACITY, "1");
        override(SessionOverrideField.REFILL_PER_SECOND, "1");
        override(SessionOverrideField.ACTION, RateLimitAction.QUEUE.name());
        override(SessionOverrideField.QUEUE_MAX_WAIT_MILLIS, "10000");
        String first = send(other, "70");
        String queued = send(other, "70");
        assertThat(other.awaitExecReport(first, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        other.stop();
        pause(Duration.ofMillis(1500));
        assertThat(orderContexts.isClOrdIdUsed(queued)).as("never reached matching").isFalse();
    }

    @Test
    @DisplayName("AC-RL-60/61: runtime venue capacity and a session override; inherit, then RESET")
    void runtimeOverrides() throws Exception {
        ArtioFixTestClient other = additionalArtioOrderEntryClient(OTHER);
        set(keys.sessionCapacity(), 2);
        set(keys.sessionRefillPerSecond(), 1);
        override(SessionOverrideField.CAPACITY, "1");
        List<String> ids = burst(other, 2, "60");
        assertThat(other.awaitExecReport(ids.get(1), TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .as("its override of 1").isEqualTo('8');
        override(SessionOverrideField.CAPACITY, SessionOverrideField.INHERIT);
        pause(Duration.ofMillis(2100));
        ids = burst(other, 3, "60");
        assertThat(other.awaitExecReport(ids.get(1), TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .as("the venue's 2 once it inherits").isEqualTo('0');
        assertThat(other.awaitExecReport(ids.get(2), TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('8');
        assertThat(config.reset(sessionKey(SessionOverrideField.CAPACITY), ADMIN, "reset")
                .thenApply(v -> config.get(sessionKey(SessionOverrideField.CAPACITY))).get(5, TimeUnit.SECONDS))
                .isEqualTo(SessionOverrideField.INHERIT);
        assertThat(config.set(sessionKey(SessionOverrideField.CAPACITY), "0", ADMIN, "out of range")
                .handle((v, e) -> e != null).get(5, TimeUnit.SECONDS)).as("refused").isTrue();
    }

    private static void assertNoReport(final ArtioFixTestClient client, final String clOrdId) {
        boolean replied;
        try {
            client.awaitExecReport(clOrdId, NO_REPLY);
            replied = true;
        } catch (final RuntimeException e) {
            replied = false;
        }
        assertThat(replied).as("no reply for " + clOrdId).isFalse();
    }

    private ConfigKey<String> sessionKey(final SessionOverrideField field) {
        String name = RateLimitKeys.sessionKeyName("MARKET", OTHER, field);
        return keys.sessionKeys().stream().filter(k -> k.key().name().equals(name)).findFirst().orElseThrow().key();
    }

    private void override(final SessionOverrideField field, final String value) throws Exception {
        set(sessionKey(field), value);
    }

    private <T> void set(final ConfigKey<T> key, final T value) throws Exception {
        config.set(key, value, ADMIN, "RateLimitSystemTest " + key.name()).get(5, TimeUnit.SECONDS);
    }

    private static List<String> burst(final ArtioFixTestClient client, final int n, final String price) {
        List<String> ids = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            ids.add(send(client, price));
        }
        return ids;
    }

    private static String send(final ArtioFixTestClient client, final String price) {
        String id = uniqueId();
        client.send(ArtioNewOrderSingleBuilder.create().clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price(price).build(), id);
        return id;
    }

    private static void pause(final Duration d) {
        long deadline = System.nanoTime() + d.toNanos();
        while (System.nanoTime() < deadline) {
            LockSupport.parkNanos(10_000_000L);
        }
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
