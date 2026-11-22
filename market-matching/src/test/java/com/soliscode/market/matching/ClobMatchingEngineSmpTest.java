/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for `ClobMatchingEngine` self-match prevention behavior.
///
/// Covers AC-SMP-01..06 — see
/// `docs/system-design/features/030-self-match-prevention/requirements.md`.
@Tag("unit")
class ClobMatchingEngineSmpTest {

    private static final int FIRM_A = 100;
    private static final int FIRM_B = 200;
    private static final int ACCOUNT_A1 = 11;
    private static final int ACCOUNT_A2 = 12;
    private static final int ACCOUNT_B1 = 21;

    // ---------- helpers ----------

    private static MutableMatchingCommand buy(final long orderId, final long price, final long qty,
                                              final int accountId, final int firmId) {
        return MatchingCommandFixtures.limitBuyWithAccount(orderId, price, qty, accountId, firmId);
    }

    private static MutableMatchingCommand sell(final long orderId, final long price, final long qty,
                                               final int accountId, final int firmId) {
        return MatchingCommandFixtures.limitSellWithAccount(orderId, price, qty, accountId, firmId);
    }

    private static @Nullable MatchingEvent findEvent(final List<MatchingEvent> events, final long orderId,
                                                     final int execType) {
        return events.stream()
                .filter(e -> e.orderId() == orderId && e.execType() == execType)
                .findFirst()
                .orElse(null);
    }

    private static long countEvents(final List<MatchingEvent> events, final long orderId, final int execType) {
        return events.stream()
                .filter(e -> e.orderId() == orderId && e.execType() == execType)
                .count();
    }

    // ---------- AC-SMP-01: NONE mode allows self-match ----------

    @Test
    @DisplayName("none mode allows self match at account level")
    void noneModeAllowsSelfMatchAtAccountLevel() {
        ClobMatchingEngine engine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.NONE, SelfMatchPreventionKey.ACCOUNT);

        // Resting sell from same account that the buy will use
        engine.submit(sell(1L, 10000L, 100L, ACCOUNT_A1, FIRM_A));

        List<MatchingEvent> events = engine.submit(buy(2L, 10000L, 100L, ACCOUNT_A1, FIRM_A));

        // Both sides fill normally — SMP is disabled
        assertThat(findEvent(events, 1L, ExecType.FILL.wireValue())).isNotNull();
        assertThat(findEvent(events, 2L, ExecType.FILL.wireValue())).isNotNull();
    }

    // ---------- AC-SMP-02: CANCEL_RESTING (account key) ----------

    @Test
    @DisplayName("cancel resting mode cancels resting order and aggressor proceeds to next level")
    void cancelRestingModeCancelsRestingOrderAndAggressorProceedsToNextLevel() {
        ClobMatchingEngine engine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_RESTING, SelfMatchPreventionKey.ACCOUNT);

        // Same-account ask at the best price (will be cancelled by SMP)
        engine.submit(sell(1L, 10000L, 100L, ACCOUNT_A1, FIRM_A));
        // Different-account ask one tick worse (the aggressor should match this one)
        engine.submit(sell(2L, 10100L, 100L, ACCOUNT_B1, FIRM_B));

        List<MatchingEvent> events = engine.submit(buy(3L, 10100L, 100L, ACCOUNT_A1, FIRM_A));

        // Resting order 1 cancelled by SMP
        MatchingEvent resting1Cancel = findEvent(events, 1L, ExecType.CANCELLED.wireValue());
        assertThat(resting1Cancel).as("resting same-account order cancelled").isNotNull();

        // Aggressor 3 fills against order 2 at 10100
        MatchingEvent aggressorFill =
                Objects.requireNonNull(findEvent(events, 3L, ExecType.FILL.wireValue()));
        assertThat(aggressorFill).as("aggressor filled at next level").isNotNull();
        assertThat(aggressorFill.fillPrice()).isEqualTo(10100L);

        // Order 2 (different account) filled
        assertThat(findEvent(events, 2L, ExecType.FILL.wireValue())).isNotNull();
    }

    @Test
    @DisplayName("cancel resting mode aggressor rests when only blocked liquidity present")
    void cancelRestingModeAggressorRestsWhenOnlyBlockedLiquidityPresent() {
        ClobMatchingEngine engine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_RESTING, SelfMatchPreventionKey.ACCOUNT);

        engine.submit(sell(1L, 10000L, 100L, ACCOUNT_A1, FIRM_A));

        List<MatchingEvent> events = engine.submit(buy(2L, 10000L, 100L, ACCOUNT_A1, FIRM_A));

        // Resting cancelled
        assertThat(findEvent(events, 1L, ExecType.CANCELLED.wireValue())).isNotNull();
        // Aggressor neither filled nor cancelled — rests on bids at 10000
        assertThat(countEvents(events, 2L, ExecType.FILL.wireValue())).isZero();
        assertThat(countEvents(events, 2L, ExecType.CANCELLED.wireValue())).isZero();
        assertThat(engine.bids().bestPrice()).isEqualTo(10000L);
    }

    // ---------- AC-SMP-03: CANCEL_AGGRESSIVE ----------

    @Test
    @DisplayName("cancel aggressive mode cancels aggressor and leaves resting intact")
    void cancelAggressiveModeCancelsAggressorAndLeavesRestingIntact() {
        ClobMatchingEngine engine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_AGGRESSIVE, SelfMatchPreventionKey.ACCOUNT);

        engine.submit(sell(1L, 10000L, 100L, ACCOUNT_A1, FIRM_A));

        List<MatchingEvent> events = engine.submit(buy(2L, 10000L, 100L, ACCOUNT_A1, FIRM_A));

        // Aggressor cancelled
        assertThat(findEvent(events, 2L, ExecType.CANCELLED.wireValue())).isNotNull();
        // Resting still on book, still 100 qty
        assertThat(engine.asks().bestPrice()).isEqualTo(10000L);
        assertThat(Objects.requireNonNull(engine.asks().peekBest()).quantity()).isEqualTo(100L);
        // No fill events
        assertThat(events.stream().anyMatch(
                e -> e.execType() == ExecType.FILL.wireValue()
                  || e.execType() == ExecType.PARTIAL_FILL.wireValue())).isFalse();
    }

    @Test
    @DisplayName("cancel aggressive mode partial fill then cancel when self match at next level")
    void cancelAggressiveModePartialFillThenCancelWhenSelfMatchAtNextLevel() {
        ClobMatchingEngine engine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_AGGRESSIVE, SelfMatchPreventionKey.ACCOUNT);

        // Different-account at the best price — this fills first
        engine.submit(sell(1L, 10000L, 50L, ACCOUNT_B1, FIRM_B));
        // Same-account at the next price — triggers SMP cancel of aggressor
        engine.submit(sell(2L, 10100L, 100L, ACCOUNT_A1, FIRM_A));

        List<MatchingEvent> events = engine.submit(buy(3L, 10100L, 100L, ACCOUNT_A1, FIRM_A));

        // Order 1 partially filled aggressor
        assertThat(findEvent(events, 1L, ExecType.FILL.wireValue())).isNotNull();
        assertThat(findEvent(events, 3L, ExecType.PARTIAL_FILL.wireValue())).isNotNull();

        // Then aggressor cancelled by SMP at order 2
        assertThat(findEvent(events, 3L, ExecType.CANCELLED.wireValue())).isNotNull();

        // Order 2 (same account) still resting
        assertThat(engine.asks().bestPrice()).isEqualTo(10100L);
    }

    // ---------- AC-SMP-04: CANCEL_BOTH ----------

    @Test
    @DisplayName("cancel both mode cancels both sides")
    void cancelBothModeCancelsBothSides() {
        ClobMatchingEngine engine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_BOTH, SelfMatchPreventionKey.ACCOUNT);

        engine.submit(sell(1L, 10000L, 100L, ACCOUNT_A1, FIRM_A));

        List<MatchingEvent> events = engine.submit(buy(2L, 10000L, 100L, ACCOUNT_A1, FIRM_A));

        assertThat(findEvent(events, 1L, ExecType.CANCELLED.wireValue())).isNotNull();
        assertThat(findEvent(events, 2L, ExecType.CANCELLED.wireValue())).isNotNull();

        // Book is empty
        assertThat(engine.bids().isEmpty()).isTrue();
        assertThat(engine.asks().isEmpty()).isTrue();
    }

    // ---------- AC-SMP-05: ACCOUNT key — same firm, different account allowed ----------

    @Test
    @DisplayName("account key does not block same firm different account")
    void accountKeyDoesNotBlockSameFirmDifferentAccount() {
        ClobMatchingEngine engine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_RESTING, SelfMatchPreventionKey.ACCOUNT);

        // Resting from account A2, aggressor from account A1 — same firm but different account
        engine.submit(sell(1L, 10000L, 100L, ACCOUNT_A2, FIRM_A));

        List<MatchingEvent> events = engine.submit(buy(2L, 10000L, 100L, ACCOUNT_A1, FIRM_A));

        // Both fill — SMP key is ACCOUNT, so different accounts are not self-match
        assertThat(findEvent(events, 1L, ExecType.FILL.wireValue())).isNotNull();
        assertThat(findEvent(events, 2L, ExecType.FILL.wireValue())).isNotNull();
    }

    // ---------- AC-SMP-06: FIRM key — same firm, different account blocked ----------

    @Test
    @DisplayName("firm key blocks same firm across accounts")
    void firmKeyBlocksSameFirmAcrossAccounts() {
        ClobMatchingEngine engine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_RESTING, SelfMatchPreventionKey.FIRM);

        engine.submit(sell(1L, 10000L, 100L, ACCOUNT_A2, FIRM_A));

        List<MatchingEvent> events = engine.submit(buy(2L, 10000L, 100L, ACCOUNT_A1, FIRM_A));

        // SMP key is FIRM — both accounts share FIRM_A so resting is cancelled
        assertThat(findEvent(events, 1L, ExecType.CANCELLED.wireValue())).isNotNull();
        // Aggressor neither filled nor cancelled — rests
        assertThat(countEvents(events, 2L, ExecType.FILL.wireValue())).isZero();
        assertThat(engine.bids().bestPrice()).isEqualTo(10000L);
    }

    // ---------- AC-SMP-07: third-party orders fill normally despite SMP-blocked liquidity ----------

    @Test
    @DisplayName("third party fills normally alongside blocked liquidity")
    void thirdPartyFillsNormallyAlongsideBlockedLiquidity() {
        ClobMatchingEngine engine = EngineFixtures.engineWithSmp(
                SelfMatchPrevention.CANCEL_RESTING, SelfMatchPreventionKey.FIRM);

        // Same firm — will be cancelled by SMP
        engine.submit(sell(1L, 10000L, 50L, ACCOUNT_A1, FIRM_A));
        // Different firm at the same price — should fill
        engine.submit(sell(2L, 10000L, 50L, ACCOUNT_B1, FIRM_B));

        List<MatchingEvent> events = engine.submit(buy(3L, 10000L, 50L, ACCOUNT_A2, FIRM_A));

        assertThat(findEvent(events, 1L, ExecType.CANCELLED.wireValue())).isNotNull();
        assertThat(findEvent(events, 2L, ExecType.FILL.wireValue())).isNotNull();
        assertThat(findEvent(events, 3L, ExecType.FILL.wireValue())).isNotNull();
    }
}
