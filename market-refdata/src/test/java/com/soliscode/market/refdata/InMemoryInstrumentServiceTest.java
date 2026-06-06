package com.soliscode.market.refdata;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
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
    void findInstrument_returnsEmpty_whenNotRegistered() {
        assertThat(svc.findInstrument(99)).isEmpty();
    }

    @Test
    void findInstrument_returnsInstrument_afterCreate() throws Exception {
        create(1, "AAPL");
        assertThat(svc.findInstrument(1)).isPresent()
                .get()
                .extracting(Instrument::symbol)
                .isEqualTo("AAPL");
    }

    @Test
    void findInstrumentBySymbol_returnsEmpty_whenNotRegistered() {
        assertThat(svc.findInstrumentBySymbol("UNKNOWN")).isEmpty();
    }

    @Test
    void findInstrumentBySymbol_returnsInstrument_afterCreate() throws Exception {
        create(2, "MSFT");
        assertThat(svc.findInstrumentBySymbol("MSFT")).isPresent()
                .get()
                .extracting(Instrument::id)
                .isEqualTo(2);
    }

    @Test
    void resolveInstrumentId_returnsId_whenFound() throws Exception {
        create(3, "GOOG");
        assertThat(svc.resolveInstrumentId("GOOG")).isEqualTo(3);
    }

    @Test
    void resolveInstrumentId_returnsMinusOne_whenNotFound() {
        assertThat(svc.resolveInstrumentId("UNKNOWN")).isEqualTo(-1);
    }

    @Test
    void allInstruments_returnsSnapshot_notLiveView() throws Exception {
        create(4, "AMZN");
        Collection<Instrument> snapshot = svc.allInstruments();
        create(5, "META");
        assertThat(snapshot).hasSize(1); // snapshot taken before second insert
    }

    // ------------------------------------------------------------------
    // createInstrument validation
    // ------------------------------------------------------------------

    @Test
    void createInstrument_fails_onNonPositiveId() {
        CompletableFuture<Instrument> f = svc.createInstrument(
                new NewInstrumentRequest(0, "SYM", 100L, 0L, 0L, 1L, 0L,
                        TradingMode.ORDER, 1L, 0L, false, null, 0, 0L, null),
                ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    void createInstrument_fails_onBlankSymbol() {
        CompletableFuture<Instrument> f = svc.createInstrument(
                new NewInstrumentRequest(7, "", 100L, 0L, 0L, 1L, 0L,
                        TradingMode.ORDER, 1L, 0L, false, null, 0, 0L, null),
                ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    void createInstrument_fails_onBlankReason() {
        CompletableFuture<Instrument> f = svc.createInstrument(req(8, "SYM"), ADMIN, "");
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    void createInstrument_fails_onDuplicateId() throws Exception {
        create(10, "AAA");
        CompletableFuture<Instrument> f = svc.createInstrument(req(10, "BBB"), ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    void createInstrument_fails_onDuplicateSymbol() throws Exception {
        create(11, "DUP");
        CompletableFuture<Instrument> f = svc.createInstrument(req(12, "DUP"), ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    void createInstrument_fails_onNonPositiveTickSize() {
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
    void updateInstrument_appliesTickSizeChange() throws Exception {
        create(20, "UPD");
        InstrumentUpdate update = new InstrumentUpdate(
                200L, null, null, null, null, null, null, null, null, null, null, null, null);
        Instrument post = svc.updateInstrument(20, update, ADMIN, REASON).get();
        assertThat(post.tickSize()).isEqualTo(200L);
    }

    @Test
    void updateInstrument_fails_onUnknownId() {
        InstrumentUpdate update = new InstrumentUpdate(
                200L, null, null, null, null, null, null, null, null, null, null, null, null);
        CompletableFuture<Instrument> f = svc.updateInstrument(999, update, ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    void updateInstrument_fails_onEmptyUpdate() throws Exception {
        create(21, "EMP");
        InstrumentUpdate empty = new InstrumentUpdate(
                null, null, null, null, null, null, null, null, null, null, null, null, null);
        CompletableFuture<Instrument> f = svc.updateInstrument(21, empty, ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    void updateInstrument_fails_onNonPositiveTickSize() throws Exception {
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
    void haltInstrument_setsHalted() throws Exception {
        create(30, "HALT");
        svc.haltInstrument(30, ADMIN, REASON).get();
        assertThat(svc.findInstrument(30)).isPresent()
                .get()
                .extracting(Instrument::halted)
                .isEqualTo(true);
    }

    @Test
    void haltInstrument_isIdempotent_whenAlreadyHalted() throws Exception {
        create(31, "HALT2");
        svc.haltInstrument(31, ADMIN, REASON).get();
        CompletableFuture<Void> second = svc.haltInstrument(31, ADMIN, REASON);
        assertThat(second).isCompleted(); // completes normally
    }

    @Test
    void haltInstrument_fails_onUnknownId() {
        CompletableFuture<Void> f = svc.haltInstrument(999, ADMIN, REASON);
        assertThat(f).isCompletedExceptionally();
    }

    @Test
    void haltInstrument_fails_onBlankReason() throws Exception {
        create(32, "HALT3");
        assertThat(svc.haltInstrument(32, ADMIN, "")).isCompletedExceptionally();
    }

    @Test
    void resumeInstrument_clearsHalted() throws Exception {
        create(33, "RES");
        svc.haltInstrument(33, ADMIN, REASON).get();
        svc.resumeInstrument(33, ADMIN, REASON).get();
        assertThat(svc.findInstrument(33)).isPresent()
                .get()
                .extracting(Instrument::halted)
                .isEqualTo(false);
    }

    @Test
    void resumeInstrument_isIdempotent_whenNotHalted() throws Exception {
        create(34, "RES2");
        CompletableFuture<Void> f = svc.resumeInstrument(34, ADMIN, REASON);
        assertThat(f).isCompleted();
    }

    // ------------------------------------------------------------------
    // suspendInstrument / unsuspendInstrument
    // ------------------------------------------------------------------

    @Test
    void suspendInstrument_setsSuspended() throws Exception {
        create(40, "SUSP");
        svc.suspendInstrument(40, ADMIN, REASON).get();
        assertThat(svc.findInstrument(40)).isPresent()
                .get()
                .extracting(Instrument::suspended)
                .isEqualTo(true);
    }

    @Test
    void suspendInstrument_isIdempotent_whenAlreadySuspended() throws Exception {
        create(41, "SUSP2");
        svc.suspendInstrument(41, ADMIN, REASON).get();
        assertThat(svc.suspendInstrument(41, ADMIN, REASON)).isCompleted();
    }

    @Test
    void unsuspendInstrument_clearsSuspended() throws Exception {
        create(42, "UNSUSP");
        svc.suspendInstrument(42, ADMIN, REASON).get();
        svc.unsuspendInstrument(42, ADMIN, REASON).get();
        assertThat(svc.findInstrument(42)).isPresent()
                .get()
                .extracting(Instrument::suspended)
                .isEqualTo(false);
    }

    @Test
    void unsuspendInstrument_isIdempotent_whenNotSuspended() throws Exception {
        create(43, "UNSUSP2");
        assertThat(svc.unsuspendInstrument(43, ADMIN, REASON)).isCompleted();
    }

    // ------------------------------------------------------------------
    // Listeners
    // ------------------------------------------------------------------

    @Test
    void onInstrumentCreated_listenerFires_withCorrectInstrument() throws Exception {
        List<Instrument> created = new ArrayList<>();
        svc.onInstrumentCreated((inst, by) -> created.add(inst));
        create(50, "LIST");
        assertThat(created).hasSize(1);
        assertThat(created.get(0).symbol()).isEqualTo("LIST");
    }

    @Test
    void onInstrumentUpdated_listenerFires_withPreviousAndCurrent() throws Exception {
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
    void onInstrumentHalted_listenerFires() throws Exception {
        create(52, "HLTL");
        List<String> reasons = new ArrayList<>();
        svc.onInstrumentHalted((inst, by, reason) -> reasons.add(reason));
        svc.haltInstrument(52, ADMIN, "market-event").get();
        assertThat(reasons).containsExactly("market-event");
    }

    @Test
    void onInstrumentResumed_listenerFires() throws Exception {
        create(53, "RESL");
        svc.haltInstrument(53, ADMIN, REASON).get();
        List<Instrument> resumed = new ArrayList<>();
        svc.onInstrumentResumed((inst, by, reason) -> resumed.add(inst));
        svc.resumeInstrument(53, ADMIN, REASON).get();
        assertThat(resumed).hasSize(1);
        assertThat(resumed.get(0).halted()).isFalse();
    }

    @Test
    void onInstrumentSuspended_listenerFires() throws Exception {
        create(54, "SUSPL");
        List<Instrument> suspended = new ArrayList<>();
        svc.onInstrumentSuspended((inst, by, reason) -> suspended.add(inst));
        svc.suspendInstrument(54, ADMIN, REASON).get();
        assertThat(suspended).hasSize(1);
        assertThat(suspended.get(0).suspended()).isTrue();
    }

    @Test
    void onInstrumentUnsuspended_listenerFires() throws Exception {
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
    void buildInstrument_createsCorrectEntity() {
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
    void applyUpdate_updatesTickSize_preservesOtherFields() {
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
    void applyInstrumentCreated_registersInBothIndexes() {
        Instrument inst = InMemoryInstrumentService.buildInstrument(req(70, "BYPASS"), 0L);
        svc.applyInstrumentCreated(inst, Principal.SYSTEM);
        assertThat(svc.findInstrument(70)).isPresent();
        assertThat(svc.findInstrumentBySymbol("BYPASS")).isPresent();
    }
}
