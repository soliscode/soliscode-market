/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OePluginManifest;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem.Kind;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0182 (Feature 040 §6.2, Rule OEP-5): the dialect says what is wrong with a request, and the
/// platform decides when it is answered, and with what code and text. A refused request changes
/// nothing. Each request here is a real one, whose view also has a problem.
@Tag("unit")
class OeRequestProblemTest {

    private static final String ORDER = "11=O-1|55=AAPL|54=1|38=100|40=2|44=100|59=0|";
    private static final String REPLACE = "11=R-1|41=O-1|55=AAPL|54=1|38=120|40=2|44=101|59=0|";
    private static final OeRequestProblem FIELD =
            new OeRequestProblem(Kind.UNSUPPORTED_FIELD, "OrderRestrictions", 529, null);
    private static final OeRequestProblem VALUE = new OeRequestProblem(Kind.UNSUPPORTED_VALUE, "Side", 54, "5");
    private static final OeRequestProblem MISSING = new OeRequestProblem(Kind.MISSING_FIELD, "OrdType", 40, null);

    private static final OeRequestProblem REPEATED = new OeRequestProblem(Kind.REPEATED_FIELD, "Side", 54, null);
    private static final OeRequestProblem UNREADABLE = new OeRequestProblem(Kind.INVALID_VALUE, "Price", 44, "abc");

    private final OeInputVenue venue = sp2Venue();

    private static OeInputVenue sp2Venue() {
        OeInputVenue sp2 = new OeInputVenue(true, ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL);
        sp2.dialect(new Fix50Sp2OeStandardPlugin());
        return sp2;
    }

    @Test
    @DisplayName("a new order's problem is its reject, with its own code and exact text, and nothing is stored")
    void aNewOrdersProblemIsItsRejectAndNothingIsStored() {
        assertThat(order(ORDER, FIELD)).endsWith(
                "=> [rejectOrder 103=11 Unsupported on FIX 5.0 SP2: OrderRestrictions (529)] no order");
        assertThat(order(ORDER, VALUE)).endsWith(
                "=> [rejectOrder 103=11 Unsupported on FIX 5.0 SP2: Side (54) value 5] no order");
        assertThat(order(ORDER, MISSING)).endsWith(
                "=> [rejectOrder 103=99 Required field missing: OrdType (40)] no order");
        assertThat(order(ORDER, UNREADABLE)).endsWith("=> [rejectOrder 103=99 Invalid Price (44)] no order");
    }

    @Test
    @DisplayName("a new order's problem is answered before an inexact value and the instrument lookup")
    void aNewOrdersProblemIsAnsweredFirst() {
        for (final String body : new String[] {ORDER.replace("44=100|", "44=100.12345678901|"),
            ORDER.replace("AAPL", "UNKNOWN"), "11=O-1|"}) {
            assertThat(order(body, null)).as(body).contains("rejectOrder").doesNotContain("OrderRestrictions");
            assertThat(order(body, FIELD)).as(body).endsWith(
                    "=> [rejectOrder 103=11 Unsupported on FIX 5.0 SP2: OrderRestrictions (529)] no order");
        }
    }

    @Test
    @DisplayName("a replace's problem is its reject, on the order it names, which does not change")
    void aReplacesProblemIsItsRejectAndTheOrderDoesNotChange() {
        String before = original();
        for (final String body : new String[] {REPLACE, REPLACE.replace("AAPL", "OTHER"),
            REPLACE.replace("54=1|", "54=2|"), REPLACE.replace("11=R-1|", "11=O-1|")}) {
            assertRefused(body, FIELD, before, "Unsupported on FIX 5.0 SP2: OrderRestrictions (529)");
            assertRefused(body, VALUE, before, "Unsupported on FIX 5.0 SP2: Side (54) value 5");
            assertRefused(body, MISSING, before, "Required field missing: OrdType (40)");
            assertRefused(body, UNREADABLE, before, "Invalid Price (44)");
        }
        assertThat(replace(REPLACE, null)).as("the same replace without a problem is taken")
                .contains("=> [replace ").contains("pendingReplace=true");
    }

    @Test
    @DisplayName("a repeated field is refused with 103=99 or 102=99 and its text, on a new order and a replace")
    void aRepeatedFieldIsRefused() {
        assertThat(order(ORDER, REPEATED)).endsWith("=> [rejectOrder 103=99 Repeated field: Side (54)] no order");
        String before = original();
        assertRefused(REPLACE, REPEATED, before, "Repeated field: Side (54)");
    }

    @Test
    @DisplayName("a cancel's problem is its reject, on the order it names, which does not change and can be cancelled")
    void aCancelsProblemIsItsReject() {
        String before = original();
        for (final OeCancelView view : List.of(cancel("O-1", "AAPL", REPEATED), cancel("O-1", "OTHER", REPEATED))) {
            assertThat(venue.cancel("", view))
                    .endsWith("=> [rejectCancel 102=99 order=true Repeated field: Side (54)] " + before);
        }
        assertThat(venue.cancel("", cancel("NOPE", "AAPL", REPEATED)))
                .contains("=> [rejectCancel 102=1 order=false Unknown OrigClOrdID: NOPE]");
        assertThat(venue.cancel("", cancel("O-1", "AAPL", null))).contains("=> [cancel ");
    }

    @Test
    @DisplayName("T-0182: nobody else's cancel or replace reaches an order, or changes it")
    void nobodyElseReachesAnOrder() {
        String before = original();
        venue.participant("STRANGER");
        assertThat(venue.cancel("", cancel("O-1", "AAPL", null)))
                .endsWith("=> [rejectCancel 102=1 order=false Unknown OrigClOrdID: O-1] " + before);
        assertThat(replace(REPLACE, null))
                .endsWith("=> [rejectCancel 102=1 order=false Unknown OrigClOrdID: O-1] " + before);
        venue.participant("CLIENT1");
        assertThat(venue.cancel("", cancel("O-1", "AAPL", null))).contains("=> [cancel ");
    }

    @Test
    @DisplayName("the version in the text is the session's dialect's, and SP2's is exactly as approved")
    void theVersionIsTheDialects() {
        Map<String, String> versions = Map.of("FIX.4.4 -", "FIX 4.4", "FIX.4.2 -", "FIX 4.2",
                "FIXT.1.1 9", "FIX 5.0 SP2", "FIXT.1.1 8", "FIX 5.0 SP1", "FIXT.1.1 7", "FIX 5.0",
                "FIXT.1.1 6", "FIX 4.4", "FIXT.1.1 10", "FIXT.1.1 ApplVerID 10", "FIX.9.9 -", "FIX.9.9");
        versions.forEach((declared, version) -> {
            String[] parts = declared.split(" ");
            OeFixFormatPlugin dialect = mock(OeFixFormatPlugin.class);
            when(dialect.manifest()).thenReturn(new OePluginManifest("custom", 1, parts[0], Optional.empty(),
                    parts[1].equals("-") ? Optional.empty() : Optional.of(parts[1]), 1024));
            OeInputVenue on = new OeInputVenue(true, ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL);
            on.dialect(dialect);
            assertThat(order(on, ORDER, FIELD)).as(declared).endsWith("=> [rejectOrder 103=11 Unsupported on "
                    + version + ": OrderRestrictions (529)] no order");
            assertThat(order(on, ORDER, VALUE)).as(declared).contains(
                    "Unsupported on " + version + ": Side (54) value 5]");
        });
    }

    private static OeCancelView cancel(final String origClOrdId, final String symbol,
            final @Nullable OeRequestProblem problem) {
        OeCancelView view = mock(OeCancelView.class);
        when(view.clOrdId()).thenReturn("X-1");
        when(view.origClOrdId()).thenReturn(origClOrdId);
        when(view.symbol()).thenReturn(symbol);
        when(view.securityId()).thenReturn("");
        when(view.securityIdSource()).thenReturn("");
        when(view.problem()).thenReturn(problem);
        return view;
    }

    @Test
    @DisplayName("a replace that could not be made anyway is answered as it was, not with its problem")
    void aReplaceThatCouldNotBeMadeAnywayIsAnsweredAsItWas() {
        original();
        assertThat(replace(REPLACE.replace("41=O-1|", "41=NOPE|"), FIELD))
                .contains("=> [rejectCancel 102=1 order=false Unknown OrigClOrdID: NOPE]");
        assertThat(replace(REPLACE.replace("44=101|", "44=101.12345678901|"), FIELD))
                .contains("=> [rejectCancel 102=99 order=true Price 101.12345678901 has more decimals");
        assertThat(replace(REPLACE, null)).contains("pendingReplace=true");
        assertThat(replace(REPLACE.replace("11=R-1|41=O-1|", "11=R-2|41=R-1|"), FIELD))
                .contains("=> [rejectCancel 102=3 order=true Order is pending replace]");
    }

    private String original() {
        String outcome = order(venue, ORDER, null);
        assertThat(outcome).contains("=> [new ").contains("] order O-1 ");
        return outcome.substring(outcome.lastIndexOf("] ") + 2);
    }

    private void assertRefused(final String body, final OeRequestProblem problem, final String before,
            final String text) {
        assertThat(replace(body, problem)).as(body)
                .endsWith("=> [rejectCancel 102=99 order=true " + text + "] " + before);
    }

    /// A new order on a venue of its own, so that its outcome is this order's alone.
    private static String order(final String body, final @Nullable OeRequestProblem problem) {
        return order(sp2Venue(), body, problem);
    }

    private static String order(final OeInputVenue on, final String body, final @Nullable OeRequestProblem problem) {
        return on.order(body, with(OeNewOrderView.class, decode('D', body), problem));
    }

    private String replace(final String body, final @Nullable OeRequestProblem problem) {
        return venue.replace(body, with(OeCancelReplaceView.class, decode('G', body), problem));
    }

    /// The request as FIX 4.4's dialect reads it.
    private static OeCancelReplaceView decode(final char msgType, final String body) {
        String fields = "35=" + msgType + '\u0001' + body.replace('|', '\u0001');
        byte[] message = ("8=FIX.4.4\u00019=" + fields.length() + '\u0001' + fields + "10=000\u0001")
                .getBytes(StandardCharsets.US_ASCII);
        OeNewOrderView[] view = new OeNewOrderView[1];
        new Fix44OeStandardPlugin().decodeApplicationMessage(msgType, message, 0, message.length,
                new OeRequestSink() {
                    @Override
                    public void onNewOrder(final OeNewOrderView request) {
                        view[0] = request;
                    }

                    @Override
                    public void onCancelReplace(final OeCancelReplaceView request) {
                        view[0] = request;
                    }

                    @Override
                    public void onCancel(final OeCancelView request) {
                        throw new AssertionError("a cancel");
                    }

                    @Override
                    public void onMassCancel(final OeMassCancelView request) {
                        throw new AssertionError("a mass cancel");
                    }
                });
        return (OeCancelReplaceView) Objects.requireNonNull(view[0]);
    }

    /// The view, with a problem.
    private static <V> V with(final Class<V> type, final OeCancelReplaceView view,
            final @Nullable OeRequestProblem problem) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> {
                    if (method.getName().equals("problem")) {
                        return problem;
                    }
                    try {
                        return method.invoke(view, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                }));
    }
}
