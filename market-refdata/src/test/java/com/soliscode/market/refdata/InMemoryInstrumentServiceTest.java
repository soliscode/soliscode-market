/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.NewInstrumentRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class InMemoryInstrumentServiceTest {

    private static final Principal ADMIN = new Principal("ops", Set.of("VENUE_OPERATOR"), null);
    private static final String REASON = "test";

    private InMemoryInstrumentService svc;

    @BeforeEach
    void setUp() {
        svc = new InMemoryInstrumentService();
    }

    private static NewInstrumentRequest req(final int id, final String symbol) {
        return new NewInstrumentRequest(id, symbol, 100L, 0L, 0L, 1L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L, null);
    }

    private Instrument create(final int id, final String symbol) throws Exception {
        return svc.createInstrument(req(id, symbol), ADMIN, REASON).get();
    }

    // ------------------------------------------------------------------
    // Reads
    // ------------------------------------------------------------------

    @Test
    @DisplayName("find instrument returns empty when not registered")
    void findInstrumentReturnsEmptyWhenNotRegistered() {
        assertThat(svc.findInstrument(99)).isEmpty();
    }

    @Test
    @DisplayName("find instrument returns instrument after create")
    void findInstrumentReturnsInstrumentAfterCreate() throws Exception {
        create(1, "AAPL");
        assertThat(svc.findInstrument(1)).isPresent()
                .get()
                .extracting(Instrument::symbol)
                .isEqualTo("AAPL");
    }

    @Test
    @DisplayName("find instrument by symbol returns empty when not registered")
    void findInstrumentBySymbolReturnsEmptyWhenNotRegistered() {
        assertThat(svc.findInstrumentBySymbol("UNKNOWN")).isEmpty();
    }

    @Test
    @DisplayName("find instrument by symbol returns instrument after create")
    void findInstrumentBySymbolReturnsInstrumentAfterCreate() throws Exception {
        create(2, "MSFT");
        assertThat(svc.findInstrumentBySymbol("MSFT")).isPresent()
                .get()
                .extracting(Instrument::id)
                .isEqualTo(2);
    }

    @Test
    @DisplayName("resolve instrument id returns id when found")
    void resolveInstrumentIdReturnsIdWhenFound() throws Exception {
        create(3, "GOOG");
        assertThat(svc.resolveInstrumentId("GOOG")).isEqualTo(3);
    }

    @Test
    @DisplayName("resolve instrument id returns minus one when not found")
    void resolveInstrumentIdReturnsMinusOneWhenNotFound() {
        assertThat(svc.resolveInstrumentId("UNKNOWN")).isEqualTo(-1);
    }

    @Test
    @DisplayName("all instruments returns snapshot not live view")
    void allInstrumentsReturnsSnapshotNotLiveView() throws Exception {
        create(4, "AMZN");
        Collection<Instrument> snapshot = svc.allInstruments();
        create(5, "META");
        assertThat(snapshot).hasSize(1); // snapshot taken before second insert
    }

    // ------------------------------------------------------------------
    // createInstrument validation
    // ------------------------------------------------------------------

    @Test
    @DisplayName("create instrument fails on non positive id")
    void createInstrumentFailsOnNonPositiveId() {
        CompletableFuture<Instrument> f = svc.createInstrument(
                new NewInstrumentRequest(0, "SYM", 100L, 0L, 0L, 1L, 0L,
                        TradingMode.ORDER, 1L, 0L, false, null, 0, 0L, null),
                ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    @DisplayName("create instrument fails on blank symbol")
    void createInstrumentFailsOnBlankSymbol() {
        CompletableFuture<Instrument> f = svc.createInstrument(
                new NewInstrumentRequest(7, "", 100L, 0L, 0L, 1L, 0L,
                        TradingMode.ORDER, 1L, 0L, false, null, 0, 0L, null),
                ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    @DisplayName("create instrument fails on blank reason")
    void createInstrumentFailsOnBlankReason() {
        CompletableFuture<Instrument> f = svc.createInstrument(req(8, "SYM"), ADMIN, "");
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    @DisplayName("create instrument fails on duplicate id")
    void createInstrumentFailsOnDuplicateId() throws Exception {
        create(10, "AAA");
        CompletableFuture<Instrument> f = svc.createInstrument(req(10, "BBB"), ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    @DisplayName("create instrument fails on duplicate symbol")
    void createInstrumentFailsOnDuplicateSymbol() throws Exception {
        create(11, "DUP");
        CompletableFuture<Instrument> f = svc.createInstrument(req(12, "DUP"), ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    @DisplayName("create instrument fails on non positive tick size")
    void createInstrumentFailsOnNonPositiveTickSize() {
        CompletableFuture<Instrument> f = svc.createInstrument(
                new NewInstrumentRequest(13, "SYM", 0L, 0L, 0L, 1L, 0L,
                        TradingMode.ORDER, 1L, 0L, false, null, 0, 0L, null),
                ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    // ------------------------------------------------------------------
    // updateInstrument
    // ------------------------------------------------------------------

    @Test
    @DisplayName("update instrument applies tick size change")
    void updateInstrumentAppliesTickSizeChange() throws Exception {
        create(20, "UPD");
        InstrumentUpdate update = new InstrumentUpdate(
                200L, null, null, null, null, null, null, null, null, null, null, null, null);
        Instrument post = svc.updateInstrument(20, update, ADMIN, REASON).get();
        assertThat(post.tickSize()).isEqualTo(200L);
    }

    @Test
    @DisplayName("update instrument fails on unknown id")
    void updateInstrumentFailsOnUnknownId() {
        InstrumentUpdate update = new InstrumentUpdate(
                200L, null, null, null, null, null, null, null, null, null, null, null, null);
        CompletableFuture<Instrument> f = svc.updateInstrument(999, update, ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    @DisplayName("update instrument fails on empty update")
    void updateInstrumentFailsOnEmptyUpdate() throws Exception {
        create(21, "EMP");
        InstrumentUpdate empty = new InstrumentUpdate(
                null, null, null, null, null, null, null, null, null, null, null, null, null);
        CompletableFuture<Instrument> f = svc.updateInstrument(21, empty, ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    @DisplayName("update instrument fails on non positive tick size")
    void updateInstrumentFailsOnNonPositiveTickSize() throws Exception {
        create(22, "TICKS");
        InstrumentUpdate bad = new InstrumentUpdate(
                -1L, null, null, null, null, null, null, null, null, null, null, null, null);
        CompletableFuture<Instrument> f = svc.updateInstrument(22, bad, ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    // ------------------------------------------------------------------
    // haltInstrument / resumeInstrument
    // ------------------------------------------------------------------

    @Test
    @DisplayName("halt instrument sets halted")
    void haltInstrumentSetsHalted() throws Exception {
        create(30, "HALT");
        svc.haltInstrument(30, ADMIN, REASON).get();
        assertThat(svc.findInstrument(30)).isPresent()
                .get()
                .extracting(Instrument::halted)
                .isEqualTo(true);
    }

    @Test
    @DisplayName("halt instrument is idempotent when already halted")
    void haltInstrumentIsIdempotentWhenAlreadyHalted() throws Exception {
        create(31, "HALT2");
        svc.haltInstrument(31, ADMIN, REASON).get();
        CompletableFuture<Void> second = svc.haltInstrument(31, ADMIN, REASON);
        assertThat(second).isCompleted(); // completes normally
    }

    @Test
    @DisplayName("halt instrument fails on unknown id")
    void haltInstrumentFailsOnUnknownId() {
        CompletableFuture<Void> f = svc.haltInstrument(999, ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    @DisplayName("halt instrument fails on blank reason")
    void haltInstrumentFailsOnBlankReason() throws Exception {
        create(32, "HALT3");
        assertThat(svc.haltInstrument(32, ADMIN, "")).isCompletedExceptionally();
    }

    @Test
    @DisplayName("resume instrument clears halted")
    void resumeInstrumentClearsHalted() throws Exception {
        create(33, "RES");
        svc.haltInstrument(33, ADMIN, REASON).get();
        svc.resumeInstrument(33, ADMIN, REASON).get();
        assertThat(svc.findInstrument(33)).isPresent()
                .get()
                .extracting(Instrument::halted)
                .isEqualTo(false);
    }

    @Test
    @DisplayName("resume instrument is idempotent when not halted")
    void resumeInstrumentIsIdempotentWhenNotHalted() throws Exception {
        create(34, "RES2");
        CompletableFuture<Void> f = svc.resumeInstrument(34, ADMIN, REASON);
        assertThat(f).isCompleted();
    }

    // ------------------------------------------------------------------
    // suspendInstrument / unsuspendInstrument
    // ------------------------------------------------------------------

    @Test
    @DisplayName("suspend instrument sets suspended")
    void suspendInstrumentSetsSuspended() throws Exception {
        create(40, "SUSP");
        svc.suspendInstrument(40, ADMIN, REASON).get();
        assertThat(svc.findInstrument(40)).isPresent()
                .get()
                .extracting(Instrument::suspended)
                .isEqualTo(true);
    }

    @Test
    @DisplayName("suspend instrument is idempotent when already suspended")
    void suspendInstrumentIsIdempotentWhenAlreadySuspended() throws Exception {
        create(41, "SUSP2");
        svc.suspendInstrument(41, ADMIN, REASON).get();
        assertThat(svc.suspendInstrument(41, ADMIN, REASON)).isCompleted();
    }

    @Test
    @DisplayName("unsuspend instrument clears suspended")
    void unsuspendInstrumentClearsSuspended() throws Exception {
        create(42, "UNSUSP");
        svc.suspendInstrument(42, ADMIN, REASON).get();
        svc.unsuspendInstrument(42, ADMIN, REASON).get();
        assertThat(svc.findInstrument(42)).isPresent()
                .get()
                .extracting(Instrument::suspended)
                .isEqualTo(false);
    }

    @Test
    @DisplayName("unsuspend instrument is idempotent when not suspended")
    void unsuspendInstrumentIsIdempotentWhenNotSuspended() throws Exception {
        create(43, "UNSUSP2");
        assertThat(svc.unsuspendInstrument(43, ADMIN, REASON)).isCompleted();
    }

    // ------------------------------------------------------------------
    // Listeners
    // ------------------------------------------------------------------

    @Test
    @DisplayName("on instrument created listener fires with correct instrument")
    void onInstrumentCreatedListenerFiresWithCorrectInstrument() throws Exception {
        List<Instrument> created = new ArrayList<>();
        svc.onInstrumentCreated((inst, by) -> created.add(inst));
        create(50, "LIST");
        assertThat(created).hasSize(1);
        assertThat(created.get(0).symbol()).isEqualTo("LIST");
    }

    @Test
    @DisplayName("on instrument updated listener fires with previous and current")
    void onInstrumentUpdatedListenerFiresWithPreviousAndCurrent() throws Exception {
        create(51, "PREV");
        List<Instrument> previous = new ArrayList<>();
        List<Instrument> current = new ArrayList<>();
        svc.onInstrumentUpdated((prev, curr, by) -> {
            previous.add(prev);
            current.add(curr);
        });
        InstrumentUpdate update = new InstrumentUpdate(
                200L, null, null, null, null, null, null, null, null, null, null, null, null);
        svc.updateInstrument(51, update, ADMIN, REASON).get();
        assertThat(previous.get(0).tickSize()).isEqualTo(100L);
        assertThat(current.get(0).tickSize()).isEqualTo(200L);
    }

    @Test
    @DisplayName("on instrument halted listener fires")
    void onInstrumentHaltedListenerFires() throws Exception {
        create(52, "HLTL");
        List<String> reasons = new ArrayList<>();
        svc.onInstrumentHalted((inst, by, reason) -> reasons.add(reason));
        svc.haltInstrument(52, ADMIN, "market-event").get();
        assertThat(reasons).containsExactly("market-event");
    }

    @Test
    @DisplayName("on instrument resumed listener fires")
    void onInstrumentResumedListenerFires() throws Exception {
        create(53, "RESL");
        svc.haltInstrument(53, ADMIN, REASON).get();
        List<Instrument> resumed = new ArrayList<>();
        svc.onInstrumentResumed((inst, by, reason) -> resumed.add(inst));
        svc.resumeInstrument(53, ADMIN, REASON).get();
        assertThat(resumed).hasSize(1);
        assertThat(resumed.get(0).halted()).isFalse();
    }

    @Test
    @DisplayName("on instrument suspended listener fires")
    void onInstrumentSuspendedListenerFires() throws Exception {
        create(54, "SUSPL");
        List<Instrument> suspended = new ArrayList<>();
        svc.onInstrumentSuspended((inst, by, reason) -> suspended.add(inst));
        svc.suspendInstrument(54, ADMIN, REASON).get();
        assertThat(suspended).hasSize(1);
        assertThat(suspended.get(0).suspended()).isTrue();
    }

    @Test
    @DisplayName("on instrument unsuspended listener fires")
    void onInstrumentUnsuspendedListenerFires() throws Exception {
        create(55, "UNSUSPL");
        svc.suspendInstrument(55, ADMIN, REASON).get();
        List<Instrument> unsuspended = new ArrayList<>();
        svc.onInstrumentUnsuspended((inst, by, reason) -> unsuspended.add(inst));
        svc.unsuspendInstrument(55, ADMIN, REASON).get();
        assertThat(unsuspended).hasSize(1);
        assertThat(unsuspended.get(0).suspended()).isFalse();
    }

    // ------------------------------------------------------------------
    // Static helpers
    // ------------------------------------------------------------------

    @Test
    @DisplayName("build instrument creates correct entity")
    void buildInstrumentCreatesCorrectEntity() {
        NewInstrumentRequest r = req(60, "BUILD");
        Instrument inst = InMemoryInstrumentService.buildInstrument(r, 999L);
        assertThat(inst.id()).isEqualTo(60);
        assertThat(inst.symbol()).isEqualTo("BUILD");
        assertThat(inst.halted()).isFalse();
        assertThat(inst.suspended()).isFalse();
        assertThat(inst.createdAtNanos()).isEqualTo(999L);
        assertThat(inst.updatedAtNanos()).isEqualTo(999L);
    }

    @Test
    @DisplayName("apply update updates tick size preserves other fields")
    void applyUpdateUpdatesTickSizePreservesOtherFields() {
        NewInstrumentRequest r = req(61, "UPD2");
        Instrument existing = InMemoryInstrumentService.buildInstrument(r, 1L);
        InstrumentUpdate update = new InstrumentUpdate(
                500L, null, null, null, null, null, null, null, null, null, null, null, null);
        Instrument post = InMemoryInstrumentService.applyUpdate(existing, update, 2L);
        assertThat(post.tickSize()).isEqualTo(500L);
        assertThat(post.symbol()).isEqualTo("UPD2");
        assertThat(post.updatedAtNanos()).isEqualTo(2L);
        assertThat(post.createdAtNanos()).isEqualTo(1L);
    }

    // ------------------------------------------------------------------
    // applyInstrumentCreated (bypass validation)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("apply instrument created registers in both indexes")
    void applyInstrumentCreatedRegistersInBothIndexes() {
        Instrument inst = InMemoryInstrumentService.buildInstrument(req(70, "BYPASS"), 0L);
        svc.applyInstrumentCreated(inst, Principal.SYSTEM);
        assertThat(svc.findInstrument(70)).isPresent();
        assertThat(svc.findInstrumentBySymbol("BYPASS")).isPresent();
    }
}
