/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem.Kind;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.session.OrderEntryCoreFixture.RecordingRejects;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0487 (Feature 040 §6.3, Rules MC-1 to MC-6): what refuses a mass cancel, in which order, and that
/// it is never answered twice, whatever fails and whoever answers.
@Tag("unit")
class MassCancelFlowTest {

    private static final OeMassCancelRequestType ALL = OeMassCancelRequestType.of("7");
    private static final OeMassCancelRequestType ONE = OeMassCancelRequestType.of("1");

    private final ArtioFixTranslator translator = mock(ArtioFixTranslator.class);
    private final OrderContextStore store = new OrderContextStore();
    private final ScheduledExecutorService timers = mock(ScheduledExecutorService.class);
    private final List<Runnable> timerTasks = new ArrayList<>();
    private final List<Long> dispatched = new ArrayList<>();
    private final List<String> reports = new ArrayList<>();
    private final RecordingRejects rejects = new RecordingRejects();
    private long failsFor = -1L;
    private @Nullable RuntimeException sinkFailure;
    private long sinkResult = 1L;

    @BeforeEach
    void setUp() {
        when(translator.dialect()).thenReturn(new Fix44OeStandardPlugin());
        when(translator.buildCancel(anyInt(), anyInt(), anyLong())).thenAnswer(call -> {
            long orderId = call.getArgument(2);
            if (orderId == failsFor) {
                throw new IllegalStateException("cannot build " + orderId);
            }
            MatchingCommand command = mock(MatchingCommand.class);
            when(command.orderId()).thenReturn(orderId);
            return command;
        });
        org.mockito.Mockito.<ScheduledFuture<?>>when(timers.schedule(any(Runnable.class), anyLong(),
                any(TimeUnit.class))).thenAnswer(call -> {
                    timerTasks.add(call.getArgument(0));
                    return mock(ScheduledFuture.class);
                });
        seed(1L, "C1", "AAPL", 1, 0);
        seed(2L, "C1", "AAPL", 1, 1);
        seed(3L, "C1", "MSFT", 2, 0);
        seed(4L, "C1", "MSFT", 2, 1);
        seed(9L, "OTHER", "AAPL", 1, 0);
    }

    private void seed(final long id, final String owner, final String symbol, final int instrument, final int side) {
        store.put(new MutableOrderContext(new OrderContext(id, "O" + id, instrument, 1, side, 0, 0, 10_000L, 100L, 0L,
                0L, 0, 7, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), symbol, null, owner));
    }

    private MassCancelFlow flow(final MassCancelTotalAffectedSemantics semantics) {
        return new MassCancelFlow(new MassActionReportIds(), translator, store, (command, sink) -> {
            if (command != null) {
                dispatched.add(command.orderId());
            }
            return true;
        }, () -> 1_800_000_000_000L, (id, asked) -> asked, semantics, 5, timers);
    }

    private OrderEntryOrigin origin(final String participant) {
        OrderEntrySink sink = mock(OrderEntrySink.class);
        when(sink.massCancelReport(any(), anyInt(), anyLong())).thenAnswer(call -> {
            RuntimeException failure = sinkFailure;
            if (failure != null) {
                throw failure;
            }
            OeMassCancelReportView v = call.getArgument(0);
            reports.add(participant + " " + v.clOrdId() + " " + v.massCancelRequestType() + v.massCancelResponse()
                    + (v.hasMassCancelRejectReason() ? " 532=" + v.massCancelRejectReason() : "")
                    + (v.hasTotalAffectedOrders() ? " 533=" + v.totalAffectedOrders() : "")
                    + (v.hasSymbol() ? " 55=" + v.symbol() : "") + (v.hasText() ? " " + v.text() : ""));
            return sinkResult;
        });
        return new OrderEntryOrigin(1, 7, participant, sink);
    }

    private static MassCancelRequestDescriptor request(final String id, final OeMassCancelRequestType type,
            final OeMassCancelSide side, final @Nullable OeRequestProblem problem) {
        return MassCancelRequestDescriptor.unnamed(id, type, side, problem);
    }

    private static MassCancelRequestDescriptor named(final OeMassCancelRequestType type, final OeMassCancelSide side,
            final MassCancelInstrument instrument, final @Nullable String symbol, final @Nullable Integer id) {
        return new MassCancelRequestDescriptor("M1", type, side, instrument, symbol, id,
                instrument == MassCancelInstrument.KNOWN ? "" : "why", null, false);
    }

    private static MassCancelRequestDescriptor all(final String id) {
        return request(id, ALL, OeMassCancelSide.ABSENT, null);
    }

    @ParameterizedTest
    @EnumSource(MassCancelTotalAffectedSemantics.class)
    @DisplayName("MC-1, MC-6: type, side and instrument combine, only the participant's own orders that match all of "
            + "them are cancelled, and only those are counted")
    void everyConditionMustMatch(final MassCancelTotalAffectedSemantics semantics) {
        OeMassCancelSide buy = OeMassCancelSide.of(OeSide.BUY);
        OeMassCancelSide sell = OeMassCancelSide.of(OeSide.SELL);
        for (final OeMassCancelRequestType type : List.of(ONE, ALL)) {
            check(semantics, named(type, buy, MassCancelInstrument.KNOWN, "AAPL", 1), " 55=AAPL", 1L);
            check(semantics, named(type, sell, MassCancelInstrument.KNOWN, "MSFT", 2), " 55=MSFT", 4L);
            check(semantics, named(type, OeMassCancelSide.ABSENT, MassCancelInstrument.KNOWN, "MSFT", 2), " 55=MSFT",
                    3L, 4L);
            check(semantics, named(type, buy, MassCancelInstrument.KNOWN, "IBM", 3), " 55=IBM");
        }
        check(semantics, request("M1", ALL, sell, null), "", 2L, 4L);
        check(semantics, all("M1"), "", 1L, 2L, 3L, 4L);
    }

    private void check(final MassCancelTotalAffectedSemantics semantics, final MassCancelRequestDescriptor request,
            final String symbol, final long... expected) {
        reports.clear();
        dispatched.clear();
        MassCancelFlow flow = flow(semantics);
        assertThat(flow.run(request, origin("C1"), rejects)).isTrue();
        assertThat(dispatched).containsExactlyInAnyOrder(java.util.Arrays.stream(expected).boxed()
                .toArray(Long[]::new));
        List.copyOf(dispatched).forEach(flow::confirmed);
        char type = request.type().value();
        assertThat(reports).containsExactly("C1 M1 " + type + type + " 533=" + expected.length + symbol);
    }

    @ParameterizedTest
    @EnumSource(MassCancelUnknownInstrument.class)
    @DisplayName("MC-3 to MC-5: each instrument that cannot be used has its answer on types 1 and 7; the setting "
            + "changes only an unknown one's, and nothing is cancelled")
    void instrumentsThatCannotBeUsed(final MassCancelUnknownInstrument setting) {
        boolean accept = setting == MassCancelUnknownInstrument.ACCEPT;
        for (final OeMassCancelRequestType type : List.of(ONE, ALL)) {
            char t = type.value();
            String rejected = "C1 M1 " + t + "0 532=";
            refused(setting, named(type, OeMassCancelSide.ABSENT, MassCancelInstrument.UNKNOWN, "ZZZ", null),
                    accept ? "C1 M1 " + t + t + " 533=0 55=ZZZ" : rejected + "1 why");
            refused(setting, named(type, OeMassCancelSide.ABSENT, MassCancelInstrument.UNKNOWN, null, null),
                    accept ? "C1 M1 " + t + t + " 533=0" : rejected + "1 why");
            refused(setting, named(type, OeMassCancelSide.ABSENT, MassCancelInstrument.CONFLICTING, "AAPL", null),
                    rejected + "1 why");
            refused(setting, named(type, OeMassCancelSide.ABSENT, MassCancelInstrument.BADLY_NAMED, "AAPL", null),
                    rejected + "99 why");
        }
        refused(setting, request("M1", ONE, OeMassCancelSide.ABSENT, null),
                "C1 M1 10 532=99 MassCancelRequestType (530) 1 requires Symbol (55) or SecurityID (48)");
    }

    private void refused(final MassCancelUnknownInstrument setting, final MassCancelRequestDescriptor request,
            final String expected) {
        for (final MassCancelTotalAffectedSemantics semantics : MassCancelTotalAffectedSemantics.values()) {
            reports.clear();
            MassCancelFlow flow = flow(semantics);
            flow.unknownInstrument(setting);
            assertThat(flow.run(request, origin("C1"), rejects)).isTrue();
            assertThat(reports).containsExactly(expected);
            assertThat(dispatched).isEmpty();
            assertThat(rejects.rejects()).isEmpty();
        }
    }

    @Test
    @DisplayName("MC-2, MC-4: the first problem is answered, a side no dialect refused is refused here, and a long "
            + "value is not repeated")
    void theFirstProblemIsAnswered() {
        OeMassCancelRequestType five = OeMassCancelRequestType.of("5");
        OeMassCancelSide sellShort = OeMassCancelSide.of(OeSide.SELL_SHORT);
        MassCancelUnknownInstrument reject = MassCancelUnknownInstrument.REJECT;
        refused(reject, request("M1", five, sellShort, OeRequestProblem.malformedField()),
                "C1 M1 50 532=99 Malformed field");
        refused(reject, request("M1", five, sellShort, null),
                "C1 M1 50 532=0 Unsupported MassCancelRequestType (530) value 5");
        for (final OeMassCancelSide side : List.of(sellShort, OeMassCancelSide.of(OeSide.SELL_SHORT_EXEMPT),
                OeMassCancelSide.INVALID)) {
            refused(reject, request("M1", ONE, side, null), "C1 M1 10 532=99 Unsupported Side (54)");
        }
        refused(reject, request("M1", ALL, sellShort, new OeRequestProblem(Kind.UNSUPPORTED_VALUE, "Side", 54, "5")),
                "C1 M1 70 532=99 Unsupported on FIX 4.4: Side (54) value 5");
        refused(reject, request("M1", ALL, sellShort, new OeRequestProblem(Kind.UNSUPPORTED_VALUE, "Side", 54,
                "x".repeat(9000))), "C1 M1 70 532=99 Invalid Side (54)");
        refused(reject, request("M1", ALL, sellShort, new OeRequestProblem(Kind.UNSUPPORTED_VALUE, "Side", 54,
                "x" + (char) 1 + "531=7")), "C1 M1 70 532=99 Invalid Side (54)"); // it would add a field
        refused(reject, request("M1", ALL, sellShort, new OeRequestProblem(Kind.INVALID_VALUE, "Symbol", 55, null)),
                "C1 M1 70 532=99 Invalid Symbol (55)");
    }

    @Test
    @DisplayName("MC-4: a type no report can repeat is a business reject, whatever else the dialect finds")
    void aTypeNoReportCanRepeatIsABusinessReject() {
        OeRequestProblem side = new OeRequestProblem(Kind.UNSUPPORTED_FIELD, "Side", 54, null);
        OeRequestProblem repeated = new OeRequestProblem(Kind.REPEATED_FIELD, "MassCancelRequestType", 530, null);
        MassCancelFlow flow = flow(MassCancelTotalAffectedSemantics.DISPATCHED);
        for (final OeRequestProblem problem : new OeRequestProblem[] {side, null}) {
            flow.run(request("M1", OeMassCancelRequestType.MISSING, OeMassCancelSide.ABSENT, problem), origin("C1"),
                    rejects);
            flow.run(request("M2", OeMassCancelRequestType.of("75"), OeMassCancelSide.ABSENT, problem), origin("C1"),
                    rejects);
        }
        flow.run(request("M3", OeMassCancelRequestType.of("75"), OeMassCancelSide.ABSENT, repeated), origin("C1"),
                rejects);
        flow.run(MassCancelRequestDescriptor.failed("M4", OeMassCancelRequestType.MISSING), origin("C1"), rejects);

        String missing = "business 5 M1 Required field missing: MassCancelRequestType (530)";
        String tooLong = "business 0 M2 Invalid MassCancelRequestType (530)";
        assertThat(rejects.rejects()).containsExactly(missing, tooLong, missing, tooLong,
                "business 0 M3 Repeated field: MassCancelRequestType (530)", "business 0 M4 Internal error");
        assertThat(reports).isEmpty();
        assertThat(dispatched).isEmpty();
    }

    @Test
    @DisplayName("a request that cannot be read, or whose orders cannot be found, gets one report and cancels nothing")
    void aFailureBeforeTheReportIsAnsweredOnce() {
        MassCancelFlow flow = flow(MassCancelTotalAffectedSemantics.DISPATCHED);
        flow.run(MassCancelRequestDescriptor.failed("M1", ALL), origin("C1"), rejects);
        when(translator.dialect()).thenThrow(new IllegalStateException("no dialect"));
        flow.run(request("M2", ALL, OeMassCancelSide.ABSENT, OeRequestProblem.malformedField()), origin("C1"),
                rejects);

        assertThat(reports).containsExactly("C1 M1 70 532=99 Internal error", "C1 M2 70 532=99 Internal error");
        assertThat(dispatched).isEmpty();
    }

    @Test
    @DisplayName("CONFIRMED: when the timer cannot be scheduled or the first cancel built, the one answer is the "
            + "failure's, and late callbacks and a retry with the same ClOrdID are not mixed up with it")
    void aFailureBeforeTheFirstDispatch() {
        MassCancelFlow flow = flow(MassCancelTotalAffectedSemantics.CONFIRMED);
        when(timers.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenThrow(new RejectedExecutionException("shut down"));
        flow.run(all("M0"), origin("C1"), rejects);
        assertThat(reports).containsExactly("C1 M0 70 532=99 Internal error");
        assertThat(flow.pendingOrders()).as("the one with no timer").isZero();

        reports.clear();
        org.mockito.Mockito.reset(timers);
        org.mockito.Mockito.<ScheduledFuture<?>>when(timers.schedule(any(Runnable.class), anyLong(),
                any(TimeUnit.class))).thenAnswer(call -> {
                    timerTasks.add(call.getArgument(0));
                    return mock(ScheduledFuture.class);
                });
        failFirstBuild();
        flow.run(all("M1"), origin("C1"), rejects);
        assertThat(reports).containsExactly("C1 M1 70 532=99 Internal error");
        assertThat(dispatched).isEmpty();
        assertThat(flow.pendingOrders()).as("the one whose first cancel failed").isZero();

        failsFor = -1L;
        restoreBuild();
        flow.run(request("M1", ALL, OeMassCancelSide.of(OeSide.SELL), null), origin("C1"), rejects);
        timerTasks.getFirst().run();   // the failed one's
        flow.confirmed(1L);            // only the failed one had it
        flow.confirmed(2L);
        assertThat(reports).as("the retry waits for its own").hasSize(1);
        flow.confirmed(4L);
        timerTasks.getLast().run();
        assertThat(reports).containsExactly("C1 M1 70 532=99 Internal error", "C1 M1 77 533=2");
        assertThat(flow.pendingOrders()).as("nothing of either is left").isZero();
    }

    private void failFirstBuild() {
        when(translator.buildCancel(anyInt(), anyInt(), anyLong())).thenThrow(new IllegalStateException("no build"));
    }

    private void restoreBuild() {
        org.mockito.Mockito.doAnswer(call -> {
            MatchingCommand command = mock(MatchingCommand.class);
            when(command.orderId()).thenReturn(call.<Long>getArgument(2));
            return command;
        }).when(translator).buildCancel(anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("CONFIRMED: when the timer has answered and the first cancel then fails, there is no second answer, "
            + "and the request counts as taken")
    void theTimerAnswersBeforeTheFirstCancelFails() {
        MassCancelFlow flow = flow(MassCancelTotalAffectedSemantics.CONFIRMED);
        when(translator.buildCancel(anyInt(), anyInt(), anyLong())).thenAnswer(call -> {
            timerTasks.getFirst().run();
            throw new IllegalStateException("no build");
        });
        assertThat(flow.run(all("M1"), origin("C1"), rejects)).isTrue();
        assertThat(reports).hasSize(1).first().asString().startsWith("C1 M1 77 533=0 TotalAffectedOrders may be");
        assertThat(dispatched).isEmpty();
        assertThat(flow.pendingOrders()).isZero();
    }

    @ParameterizedTest
    @EnumSource(MassCancelTotalAffectedSemantics.class)
    @DisplayName("a later cancel that fails does not stop the others, and is not answered again")
    void aLaterCancelThatFailsDoesNotStopTheOthers(final MassCancelTotalAffectedSemantics semantics) {
        MassCancelFlow flow = flow(semantics);
        List<Long> order = new ArrayList<>();
        store.enumerateOpenOrders(1, "C1", ctx -> order.add(ctx.orderId()));
        failsFor = order.get(1);
        assertThat(flow.run(all("M1"), origin("C1"), rejects)).isTrue();

        assertThat(dispatched).hasSize(3).doesNotContain(failsFor);
        if (semantics == MassCancelTotalAffectedSemantics.CONFIRMED) {
            List.copyOf(dispatched).forEach(flow::confirmed);
            assertThat(reports).as("the timer's to send").isEmpty();
            timerTasks.getFirst().run();
            assertThat(reports).hasSize(1).first().asString().startsWith("C1 M1 77 533=3 TotalAffectedOrders may be");
        } else {
            assertThat(reports).containsExactly("C1 M1 77 533=4");
        }
    }

    @Test
    @DisplayName("#447: two participants' requests with one ClOrdID and different orders each get their own report")
    void twoRequestsWithOneClOrdId() {
        MassCancelFlow flow = flow(MassCancelTotalAffectedSemantics.CONFIRMED);
        flow.run(all("M1"), origin("C1"), rejects);
        flow.run(all("M1"), origin("OTHER"), rejects);
        flow.confirmed(9L);
        assertThat(reports).containsExactly("OTHER M1 77 533=1");
        for (final long id : new long[] {1L, 2L, 3L, 4L}) {
            flow.confirmed(id);
        }
        timerTasks.forEach(Runnable::run);
        assertThat(reports).containsExactly("OTHER M1 77 533=1", "C1 M1 77 533=4");
    }

    @Test
    @DisplayName("a deferred report whose sink throws is let go, and throws nothing into the poller or the timer")
    void aDeferredReportWhoseSinkThrows() {
        MassCancelFlow flow = flow(MassCancelTotalAffectedSemantics.CONFIRMED);
        flow.run(request("M1", ALL, OeMassCancelSide.of(OeSide.BUY), null), origin("C1"), rejects);
        flow.run(request("M2", ALL, OeMassCancelSide.of(OeSide.SELL), null), origin("C1"), rejects);
        sinkFailure = new IllegalStateException("a symbol too long to encode");
        flow.confirmed(1L);
        flow.confirmed(3L);                // the poller's
        assertThat(flow.pendingOrders()).as("only the second's").isEqualTo(2);
        timerTasks.getLast().run();        // the timer's
        assertThat(flow.pendingOrders()).as("nothing of either is left").isZero();
        sinkFailure = null;

        flow.confirmed(2L);
        flow.confirmed(4L);
        timerTasks.forEach(Runnable::run);
        assertThat(reports).as("neither is answered again").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(longs = {OrderEntrySink.NOT_STORED, OeOutboundSender.ENCODE_FAILED, -1L, 0L, 1L})
    @DisplayName("a deferred report the sink refuses is logged with its ClOrdID and session, on the poller and the "
            + "timer, and is let go without another attempt; one it takes is not logged")
    void aDeferredReportTheSinkRefusesIsLogged(final long result) {
        for (final boolean timer : new boolean[] {false, true}) {
            reports.clear();
            MassCancelFlow flow = flow(MassCancelTotalAffectedSemantics.CONFIRMED);
            flow.run(request("LOST-" + timer, ALL, OeMassCancelSide.of(OeSide.BUY), null), origin("C1"), rejects);
            sinkResult = result;
            PrintStream standardError = System.err;
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            try {
                System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
                if (timer) {
                    timerTasks.getLast().run();
                } else {
                    flow.confirmed(1L);
                    flow.confirmed(3L);
                }
            } finally {
                System.setErr(standardError);
                sinkResult = 1L;
            }
            String expected = "Mass cancel ClOrdID=LOST-" + timer + ": its report to session 1 was not sent";
            if (result < 0L) {
                assertThat(captured.toString(StandardCharsets.UTF_8)).contains(expected);
            } else {
                assertThat(captured.toString(StandardCharsets.UTF_8)).doesNotContain(expected);
            }
            assertThat(flow.pendingOrders()).isZero();
            timerTasks.getLast().run();
            assertThat(reports).as("one attempt").hasSize(1);
        }
    }

    @Test
    @DisplayName("FIXP: an immediate report that is not stored, or throws, cancels nothing and is not accepted")
    void anImmediateReportThatIsNotStored() {
        sinkResult = OrderEntrySink.NOT_STORED;
        for (final MassCancelTotalAffectedSemantics semantics : MassCancelTotalAffectedSemantics.values()) {
            MassCancelFlow flow = flow(semantics);
            assertThat(flow.run(request("M1", ONE, OeMassCancelSide.ABSENT, null), origin("C1"), rejects))
                    .as("a refusal, %s", semantics).isFalse();
            assertThat(flow.run(MassCancelRequestDescriptor.failed("M1", ALL), origin("C1"), rejects)).isFalse();
        }
        MassCancelFlow flow = flow(MassCancelTotalAffectedSemantics.DISPATCHED);
        assertThat(flow.run(all("M1"), origin("C1"), rejects)).isFalse();
        sinkFailure = new IllegalStateException("cannot encode");
        assertThatThrownBy(() -> flow.run(all("M1"), origin("C1"), rejects)).isSameAs(sinkFailure);
        assertThat(dispatched).isEmpty();
    }
}
