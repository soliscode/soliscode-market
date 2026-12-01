/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem.Kind;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.session.OrderEntryCoreFixture.RecordingRejects;
import com.soliscode.market.session.fixoe.SafeOePluginProxy;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0182 (Feature 040 §6.2): a mass cancel its dialect finds something wrong with cancels nothing,
/// and is answered after the throttle's step 11, which counts it.
@Tag("unit")
class OeMassCancelProblemTest {

    private static final OeRequestProblem SIDE = new OeRequestProblem(Kind.UNSUPPORTED_FIELD, "Side", 54, null);
    private static final String SIDE_TEXT = "Unsupported on FIX 5.0 SP2: Side (54)";

    private final OrderEntryCoreFixture fixture = new OrderEntryCoreFixture();
    private final RecordingRejects rejects = new RecordingRejects();

    @Test
    @DisplayName("an unsupported field or type is answered with a rejected 35=r, 532=99 or 0, and cancels nothing")
    void anUnsupportedFieldOrTypeIsAnsweredWithARejectedReport() {
        seed();
        send(view("1", SIDE, null));   // type 1 with no symbol: the problem, not the missing symbol
        send(view("7", SIDE, "AAPL"));
        send(view("3", new OeRequestProblem(Kind.UNSUPPORTED_VALUE, "MassCancelRequestType", 530, "3"), "AAPL"));

        assertThat(fixture.reports()).containsExactly("mass cancel M1 1 0 - 99 " + SIDE_TEXT,
                "mass cancel M1 7 0 - 99 " + SIDE_TEXT, "mass cancel M1 3 0 - 0 Unsupported on FIX 5.0 SP2: "
                        + "MassCancelRequestType (530) value 3");
        assertNothingCancelled(List.of());
    }

    @Test
    @DisplayName("a missing type is a 35=j with 380=5, one too long with 380=0, and neither cancels anything")
    void aMissingTypeAndOneTooLongAreBusinessRejects() {
        seed();
        send(view("", new OeRequestProblem(Kind.MISSING_FIELD, "MassCancelRequestType", 530, null), "AAPL"));
        send(view("17", new OeRequestProblem(Kind.INVALID_VALUE, "MassCancelRequestType", 530, "17"), "AAPL"));

        assertThat(fixture.reports()).isEmpty();
        assertNothingCancelled(List.of("business 5 M1 Required field missing: MassCancelRequestType (530)",
                "business 0 M1 Invalid MassCancelRequestType (530)"));
    }

    @Test
    @DisplayName("a repeated field is a rejected 35=r with 532=99, a repeated type a 35=j, and nothing is cancelled")
    void aRepeatedFieldCancelsNothing() {
        seed();
        send(view("7", new OeRequestProblem(Kind.REPEATED_FIELD, "Symbol", 55, null), "AAPL"));
        assertThat(fixture.reports()).containsExactly("mass cancel M1 7 0 - 99 Repeated field: Symbol (55)");
        send(view("7", new OeRequestProblem(Kind.REPEATED_FIELD, "MassCancelRequestType", 530, null), "AAPL"));
        assertThat(fixture.reports()).hasSize(1);
        assertNothingCancelled(List.of("business 0 M1 Repeated field: MassCancelRequestType (530)"));
    }

    @Test
    @DisplayName("T-0487: what refuses a request is answered before its side and instrument are read, whose failure "
            + "cannot change the answer")
    void aRefusedRequestsSideAndInstrumentAreNotRead() {
        seed();
        send(failing("7", new OeRequestProblem(Kind.REPEATED_FIELD, "MassCancelRequestType", 530, null)));
        send(failing("", null));
        send(failing("75", null));
        send(failing("7", SIDE));
        send(failing("5", null));
        for (final OeMassCancelSide side : List.of(OeMassCancelSide.of(OeSide.SELL_SHORT), OeMassCancelSide.INVALID)) {
            OeMassCancelView view = failing("7", null);
            doReturn(side).when(view).side();
            send(view);
        }

        assertThat(fixture.reports()).containsExactly("mass cancel M1 7 0 - 99 " + SIDE_TEXT,
                "mass cancel M1 5 0 - 0 Unsupported MassCancelRequestType (530) value 5",
                "mass cancel M1 7 0 - 99 Unsupported Side (54)", "mass cancel M1 7 0 - 99 Unsupported Side (54)");
        assertNothingCancelled(List.of("business 0 M1 Repeated field: MassCancelRequestType (530)",
                "business 5 M1 Required field missing: MassCancelRequestType (530)",
                "business 0 M1 Invalid MassCancelRequestType (530)"));
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    @DisplayName("T-0487: when decoding fails after a whole view, a type no report can have is a 35=j with the view's "
            + "ClOrdID, and any other a 35=r")
    void whenDecodingFailsATypeNoReportCanHaveIsABusinessReject(final boolean proxied, final boolean throwing) {
        seed();
        OeMassCancelView[] next = new OeMassCancelView[1];
        OeFixFormatPlugin dialect = mock(OeFixFormatPlugin.class);
        when(dialect.manifest()).thenReturn(new Fix50Sp2OeStandardPlugin().manifest());
        when(dialect.decodeApplicationMessage(anyLong(), any(), anyInt(), anyInt(), any())).thenAnswer(call -> {
            call.<OeRequestSink>getArgument(4).onMassCancel(next[0]);
            if (throwing) {
                throw new IllegalStateException("a plugin's fault");
            }
            return false;
        });
        fixture.dialect(proxied ? new SafeOePluginProxy(dialect) : dialect);
        for (final Kind kind : List.of(Kind.REPEATED_FIELD, Kind.MISSING_FIELD, Kind.INVALID_VALUE)) {
            next[0] = view("7", new OeRequestProblem(kind, "MassCancelRequestType", 530, null), null);
            fixture.rawMassCancel("35=q|", rejects);
        }
        assertThat(fixture.reports()).isEmpty();
        for (final OeRequestProblem problem : new OeRequestProblem[] {SIDE, null}) {
            next[0] = view("7", problem, null);
            fixture.rawMassCancel("35=q|", rejects);
        }

        String report = "mass cancel M1 7 0 - 99 Internal error";
        assertThat(fixture.reports()).containsExactly(report, report);
        String reject = "business 0 M1 Internal error";
        assertNothingCancelled(List.of(reject, reject, reject));
    }

    private static OeMassCancelView failing(final String type, final @Nullable OeRequestProblem problem) {
        OeMassCancelView view = mock(OeMassCancelView.class);
        IllegalStateException fault = new IllegalStateException("a plugin's fault");
        when(view.clOrdId()).thenReturn("M1");
        when(view.massCancelRequestType()).thenReturn(OeMassCancelRequestType.of(type));
        when(view.problem()).thenReturn(problem);
        when(view.side()).thenThrow(fault);
        when(view.hasSymbol()).thenThrow(fault);
        return view;
    }

    @Test
    @DisplayName("the same request with no problem cancels the orders on both sides")
    void theSameRequestWithNoProblemCancelsTheOrders() {
        seed();
        send(view("7", null, null));
        assertThat(fixture.reports()).containsExactly("mass cancel M1 7 7 2 - ");
        assertThat(fixture.commands()).contains("cancel 1 1 900", "cancel 1 1 901");
    }

    private void seed() {
        fixture.dialect(new Fix50Sp2OeStandardPlugin());
        fixture.seedOrder(900L, "O1", "AAPL", 100L);
        fixture.seedOrder(901L, "O2", "AAPL", 100L);
    }

    private void send(final OeMassCancelView request) {
        fixture.core().massCancel(request, fixture.origin(), rejects);
    }

    private void assertNothingCancelled(final List<String> expected) {
        assertThat(rejects.rejects()).containsExactlyElementsOf(expected);
        assertThat(fixture.commands()).isEmpty();
        assertThat(fixture.order(900L).leavesQty()).isEqualTo(100L);
        assertThat(fixture.order(901L).leavesQty()).isEqualTo(100L);
    }

    private static OeMassCancelView view(final String type, final @Nullable OeRequestProblem problem,
            final @Nullable String symbol) {
        OeMassCancelView view = mock(OeMassCancelView.class);
        when(view.clOrdId()).thenReturn("M1");
        when(view.massCancelRequestType()).thenReturn(OeMassCancelRequestType.of(type));
        when(view.hasSymbol()).thenReturn(symbol != null);
        when(view.symbol()).thenReturn(symbol != null ? symbol : "");
        when(view.securityId()).thenReturn("");
        when(view.securityIdSource()).thenReturn("");
        when(view.side()).thenReturn(OeMassCancelSide.ABSENT);
        when(view.problem()).thenReturn(problem);
        return view;
    }
}
