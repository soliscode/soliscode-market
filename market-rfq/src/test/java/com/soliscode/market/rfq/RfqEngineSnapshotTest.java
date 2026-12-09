/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.transport.codec.sbe.RfqCommandCodec;

import static com.soliscode.market.rfq.RiskFixture.FIRM_AC;
import static com.soliscode.market.rfq.RiskFixture.FIRM_REQUESTER;
import static com.soliscode.market.rfq.RiskFixture.INSTRUMENT;
import static com.soliscode.market.rfq.RiskFixture.QTY;
import static com.soliscode.market.rfq.RiskFixture.START;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/// ADR 066 (T-0614, sections 1, 2 and 4): the engine as RFQ's clustered service: commands applied under the
/// cluster's numbers and log times, the start command applying only the run's settings, timers on
/// [KeyedRfqTimers], and the snapshot restored into a fresh engine (the port not called), its version guarded.
@Tag("unit")
class RfqEngineSnapshotTest {

    private static final int REQUESTER = (1 << 16) | 1;
    private static final int DEALER = (2 << 16) | 1;
    private static final NotionalBasis BASIS = new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 10L);

    private final List<String> calls = new ArrayList<>();
    private final ListRfqEventJournal journal = new ListRfqEventJournal();
    private final KeyedRfqTimers timers = new KeyedRfqTimers(port(calls));
    private final RfqEngine engine = engine(journal, timers);
    private long seq;

    private static KeyedRfqTimers.TimerPort port(final List<String> calls) {
        return new KeyedRfqTimers.TimerPort() {
            @Override public void schedule(final long correlationId, final long deadlineMs) {
                calls.add("s" + correlationId + "@" + deadlineMs);
            }
            @Override public void cancel(final long correlationId) {
                calls.add("c" + correlationId);
            }
        };
    }

    private static RfqEngine engine(final ListRfqEventJournal journalArg, final RfqTimers timersArg) {
        RfqEngine e = new RfqEngine(new RfqProcessorPool(8, 8, new QuoteTypeEnforcer(false, 1)),
            new RfqCommandConsumer(new MpscArrayQueue<>(16)),
            new RfqEventPublisher(journalArg, new RfqEngineTestSupport.AlwaysHeldLeaseManager()),
            new BestPriceStrategy(), RfqTradeReporter.none(), null, timersArg, new QuoteTypeEnforcer(false, 1), 8,
            true, true, 0, RfqRunSettings.EXECUTION_EXPLICIT, 30, 0, 120L);
        e.setClustered(true);
        return e;
    }

    private void apply(final long timeMs, final RfqCommand command) {
        engine.applyLogged(++seq, timeMs, command);
    }

    /// Two logons, RFQ 1 and the dealer's quote 1 valid for a minute, and the requester's hit: its check pending.
    private long hitPending() {
        return hitPending(RiskFixture.terms(false));
    }

    /// As [#hitPending()], RFQ 1 opened under `terms`.
    private long hitPending(final RfqInstrumentTerms terms) {
        apply(START, RiskFixture.logon(DEALER, "DLR", true, FIRM_AC));
        apply(START, RiskFixture.logon(REQUESTER, "BUY", false, FIRM_REQUESTER));
        TestRfqCommand request = TestRfqCommand.quoteRequest(0L, REQUESTER, INSTRUMENT, 0, QTY);
        request.terms = terms;
        apply(START, request);
        TestRfqCommand quote = TestRfqCommand.quote(1L, DEALER, 0L, 99_000L, 100_000L, QTY, 1);
        quote.expireTimeMs = START + 60_000L;
        apply(START + 10L, quote);
        apply(START + 20L, TestRfqCommand.hitLift(1L, REQUESTER, 1L));
        return journal.all().stream().filter(e -> e.eventType() == RfqEvent.RISK_CHECK).toList().getLast()
            .checkId();
    }

    @Test
    @DisplayName("a command applied under the cluster's number and time: the check id from the number")
    void aCommandAppliedUnderTheClustersNumberAndTime() {
        long checkId = hitPending();

        assertThat(engine.lastSeqNo()).isEqualTo(seq);
        assertThat(checkId).isEqualTo((seq << 16) | 1L);
        assertThat(calls).as("window, quote expiry, risk timeout, each a fresh id").hasSize(3);
        assertThat(timers.size()).isEqualTo(3);
    }

    @Test
    @DisplayName("on a cluster the start command applies the run's settings only")
    void onAClusterTheStartCommandAppliesTheRunsSettingsOnly() {
        hitPending();
        int before = journal.all().size();
        int armed = calls.size();

        apply(START + 30L, new RfqStartCommand(RfqEngineTestSupport.settings(RfqRunSettings.RESTART_END)));

        assertThat(journal.all()).hasSize(before);
        assertThat(engine.processorOf(1L)).isNotNull();
        assertThat(engine.liveSessions()).containsKeys(REQUESTER, DEALER);
        assertThat(calls).as("nothing re-armed").hasSize(armed);
        assertThat(engine.venueStartTimeMs()).isEqualTo(START + 30L);
    }

    @Test
    @DisplayName("an RFQ that ends cancels its timers")
    void anRfqThatEndsCancelsItsTimers() {
        long checkId = hitPending();
        calls.clear();

        apply(START + 40L, TestRfqCommand.riskAnswer(checkId, RfqCommand.RISK_PASS, "", 0, 0));

        assertThat(calls).containsExactlyInAnyOrder("c1", "c2", "c3");
        assertThat(timers.size()).isZero();
    }

    @Test
    @DisplayName("a timer event of a current id becomes its expiry; the snapshot restores the timers without the port")
    void theSnapshotRestoresTheTimersWithoutThePort() {
        hitPending();
        byte[] snapshot = engine.snapshot();
        List<String> restoredCalls = new ArrayList<>();
        ListRfqEventJournal restoredJournal = new ListRfqEventJournal();
        KeyedRfqTimers restoredTimers = new KeyedRfqTimers(port(restoredCalls));
        RfqEngine restored = engine(restoredJournal, restoredTimers);

        restored.restore(snapshot);

        assertThat(restoredCalls).isEmpty();
        assertThat(restoredJournal.all()).isEmpty();
        assertThat(restored.snapshot()).isEqualTo(snapshot);
        assertThat(restored.stateDigest()).isEqualTo(engine.stateDigest());
        assertThat(restored.pendingCheckCount()).isOne();
        RfqCommand risk = timers.timerFired(3L);
        RfqCommand restoredRisk = restoredTimers.timerFired(3L);
        assertThat(restoredRisk).isEqualTo(risk);
        int before = journal.all().size();
        engine.applyLogged(seq + 1, START + 5_000L, risk);
        restored.applyLogged(seq + 1, START + 5_000L, restoredRisk);
        assertThat(restoredJournal.all()).hasSize(journal.all().size() - before);
        assertThat(restored.snapshot()).isEqualTo(engine.snapshot());
    }

    @Test
    @DisplayName("effects waiting for a pending check round-trip and are applied alike after the answer")
    void effectsWaitingForAPendingCheckRoundTrip() {
        long checkId = hitPending();
        TestRfqCommand update = TestRfqCommand.quote(1L, DEALER, 0L, 98_000L, 99_000L, QTY, 1);
        apply(START + 30L, update); // the held quote's update waits
        TestRfqCommand pass = new TestRfqCommand();
        pass.commandType = 6;
        pass.sessionId = DEALER;
        pass.rfqId = 1L;
        apply(START + 40L, pass); // the held dealer's pass waits
        assertThat(engine.processorOf(1L).selection().waitingCount()).isEqualTo(2);
        ListRfqEventJournal restoredJournal = new ListRfqEventJournal();
        RfqEngine restored = engine(restoredJournal, new KeyedRfqTimers(port(new ArrayList<>())));

        restored.restore(engine.snapshot());
        int before = journal.all().size();
        RfqCommand refusal = TestRfqCommand.riskAnswer(checkId, RfqCommand.RISK_REQUESTER_LIMIT, "Limit", 0, 0);
        engine.applyLogged(seq + 1, START + 50L, refusal);
        restored.applyLogged(seq + 1, START + 50L, refusal);

        assertThat(restoredJournal.all()).hasSize(journal.all().size() - before).isNotEmpty();
        assertThat(restored.snapshot()).isEqualTo(engine.snapshot());
    }

    @Test
    @DisplayName("ADR 067: the held cuts' ids and the RFQ's notional basis round-trip; the markers and legs carry them")
    void theHeldCutsIdsAndTheNotionalBasisRoundTrip() {
        long checkId = hitPending(withBasis(RiskFixture.terms(false), BASIS));
        apply(START + 30L, RiskFixture.cut(20_261_208L, 11L));
        apply(START + 31L, RiskFixture.cut(20_261_209L, 12L));
        assertThat(journal.all()).filteredOn(e -> e.eventType() == RfqEvent.EOD_CUT).as("held").isEmpty();
        ListRfqEventJournal restoredJournal = new ListRfqEventJournal();
        RfqEngine restored = engine(restoredJournal, new KeyedRfqTimers(port(new ArrayList<>())));

        restored.restore(engine.snapshot());
        assertThat(restored.stateDigest()).isEqualTo(engine.stateDigest());
        restored.applyLogged(seq + 1, START + 40L, TestRfqCommand.riskAnswer(checkId, RfqCommand.RISK_PASS, "", 0, 0));

        assertThat(restoredJournal.all()).filteredOn(e -> e.eventType() == RfqEvent.TRADE_EXECUTED).hasSize(2)
            .allSatisfy(e -> assertThat(e.notionalBasis()).isEqualTo(BASIS));
        assertThat(restoredJournal.all()).filteredOn(e -> e.eventType() == RfqEvent.EOD_CUT)
            .extracting(RfqEvent::price, RfqEvent::tradeId)
            .containsExactly(tuple(20_261_208L, 11L), tuple(20_261_209L, 12L));
    }

    @Test
    @DisplayName("ADR 067: the RFQ's notional basis is in the state's digest")
    void theNotionalBasisIsInTheStatesDigest() {
        hitPending(withBasis(RiskFixture.terms(false), BASIS));
        RfqEngineSnapshotTest other = new RfqEngineSnapshotTest();
        other.hitPending();

        assertThat(engine.stateDigest()).isNotEqualTo(other.engine.stateDigest());
    }

    private static RfqInstrumentTerms withBasis(final RfqInstrumentTerms t, final NotionalBasis basis) {
        return new RfqInstrumentTerms(t.disclosure(), t.dealerFeedback(), t.showsSize(), t.minQuoteSize(),
            t.quoteLife(), t.maxDealers(), t.minDealers(), t.anonymousMinDealers(), t.singleDealerWindow(),
            t.sealedPresentation(), t.windowType(), t.windowDurationMs(), t.windowMinDealers(), t.dealerListKind(),
            t.dealerCompIds(), basis);
    }

    @Test
    @DisplayName("a cluster's snapshot is refused by an engine on other timers, and so are trailing bytes")
    void aClustersSnapshotIsRefusedByAnEngineOnOtherTimers() {
        hitPending();
        byte[] snapshot = engine.snapshot();
        byte[] longer = java.util.Arrays.copyOf(snapshot, snapshot.length + 1);

        assertThatThrownBy(() -> engine(new ListRfqEventJournal(),
            new RfqTimerCommandPublisher(new RfqEngineTestSupport.NoopTransport())).restore(snapshot))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("KeyedRfqTimers");
        assertThatThrownBy(() -> engine(new ListRfqEventJournal(), new KeyedRfqTimers(port(new ArrayList<>())))
            .restore(longer)).isInstanceOf(IllegalStateException.class).hasMessageContaining("left");
        assertThatThrownBy(() -> engine(new ListRfqEventJournal(), new KeyedRfqTimers(port(new ArrayList<>())))
            .restore(java.util.Arrays.copyOf(snapshot, 20))).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("truncated");
    }

    @Test
    @DisplayName("a snapshot of another magic or schema version is refused")
    void aSnapshotOfAnotherSchemaIsRefused() {
        byte[] snapshot = engine.snapshot();
        byte[] schema = snapshot.clone();
        schema[8] = 19;
        byte[] magic = snapshot.clone();
        magic[0] = 0;

        for (final byte[] other : List.of(schema, magic)) {
            assertThatThrownBy(() -> engine(new ListRfqEventJournal(), new KeyedRfqTimers(port(new ArrayList<>())))
                .restore(other)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("a snapshot of another version, or into an engine not fresh, is refused")
    void aSnapshotOfAnotherVersionIsRefused() {
        hitPending();
        byte[] snapshot = engine.snapshot();
        byte[] other = snapshot.clone();
        other[4] = 1; // the snapshot version before ADR 067

        assertThatThrownBy(() -> engine(new ListRfqEventJournal(), new KeyedRfqTimers(port(new ArrayList<>())))
            .restore(other)).isInstanceOf(IllegalStateException.class).hasMessageContaining("snapshot version 1");
        assertThatThrownBy(() -> engine.restore(snapshot)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("fresh engine");
    }

    @Test
    @DisplayName("the snapshot's RFQ schema version is the RFQ codecs'")
    void theSnapshotsSchemaVersionIsTheCodecs() {
        assertThat(RfqSnapshots.RFQ_SCHEMA_VERSION).isEqualTo(RfqCommandCodec.SCHEMA_VERSION);
    }
}
