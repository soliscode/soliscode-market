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

import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem.Kind;
import com.soliscode.market.session.OrderEntryCoreFixture.RecordingRejects;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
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
        when(view.problem()).thenReturn(problem);
        return view;
    }
}
