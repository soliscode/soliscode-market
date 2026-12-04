/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecInst;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeSide;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0513 (ADR 056, section 5) — the copy of a report view that a gateway holds while a session's
/// tail is fetched: it has every value of the original, as the view's interface gives them, and
/// keeps them when the original is filled again (its texts are its own).
@Tag("unit")
class MutableOeViewCopyTest {

    @Test
    @DisplayName("a copy of an execution report view has every value of the original, and keeps them when the "
            + "original and its texts change")
    void anExecReportCopyHasEveryValueAndIsIndependent() throws ReflectiveOperationException {
        StringBuilder[] texts = texts("EX-1", "CL-1", "ORIG-1", "AAPL", "20261231", "ACCT-1", "a text", "MSR-1");
        MutableOeExecReportView original = filled(texts);
        Map<String, String> before = values(OeExecReportView.class, original);
        assertThat(before).as("every getter of the interface is compared").hasSize(50 + OeExecInst.values().length);
        assertThat(before).as("the original is filled: no value is left at an empty view's")
                .doesNotContainEntry("hasFill", "false").doesNotContainEntry("text", "")
                .containsEntry("execId", "EX-1").containsEntry("massStatusReqId", "MSR-1");
        Map<String, String> empty = values(OeExecReportView.class, new MutableOeExecReportView());
        for (final Map.Entry<String, String> value : before.entrySet()) {
            if (!value.getKey().startsWith("execInst(")) {
                assertThat(value.getValue()).as("%s differs from an empty view's, so a copy that left it out "
                        + "would be seen", value.getKey()).isNotEqualTo(empty.get(value.getKey()));
            }
        }
        assertThat(before).containsEntry("execInst(ALL_OR_NONE)", "true")
                .containsEntry("execInst(DO_NOT_INCREASE)", "false");

        MutableOeExecReportView copy = original.copy();

        assertThat(copy).isNotSameAs(original);
        assertThat(values(OeExecReportView.class, copy)).isEqualTo(before);

        // The original's texts are the poller's own buffers, written again for the next report.
        for (final StringBuilder text : texts) {
            text.setLength(0);
            text.append("OVERWRITTEN");
        }
        assertThat(original.execId().toString()).isEqualTo("OVERWRITTEN");
        assertThat(values(OeExecReportView.class, copy)).as("the copy holds its own texts").isEqualTo(before);
        original.reset();
        assertThat(values(OeExecReportView.class, original)).isEqualTo(empty);
        assertThat(values(OeExecReportView.class, copy)).as("and its own values").isEqualTo(before);
    }

    @Test
    @DisplayName("a copy of an empty execution report view is an empty view")
    void aCopyOfAnEmptyExecReportIsEmpty() throws ReflectiveOperationException {
        MutableOeExecReportView empty = new MutableOeExecReportView();

        assertThat(values(OeExecReportView.class, empty.copy())).isEqualTo(values(OeExecReportView.class, empty));
    }

    @Test
    @DisplayName("a copy of a cancel reject view has every value of the original, and keeps them when the "
            + "original is filled again")
    void aCancelRejectCopyHasEveryValueAndIsIndependent() throws ReflectiveOperationException {
        StringBuilder[] texts = texts("ORDER-7", "CXL-1", "ORD-9", "too late");
        MutableOeCancelRejectView original = new MutableOeCancelRejectView();
        original.set(texts[0], texts[1], texts[2], OeOrdStatus.PARTIALLY_FILLED, true, 3, texts[3]);
        Map<String, String> before = values(OeCancelRejectView.class, original);
        assertThat(before).hasSize(10).containsEntry("orderId", "ORDER-7").containsEntry("clOrdId", "CXL-1")
                .containsEntry("origClOrdId", "ORD-9").containsEntry("ordStatus", "PARTIALLY_FILLED")
                .containsEntry("responseToCancel", "true").containsEntry("cancelRejectReason", "3")
                .containsEntry("text", "too late").containsEntry("hasClOrdId", "true")
                .containsEntry("hasOrigClOrdId", "true").containsEntry("hasText", "true");

        MutableOeCancelRejectView copy = original.copy();

        assertThat(copy).isNotSameAs(original);
        assertThat(values(OeCancelRejectView.class, copy)).isEqualTo(before);
        for (final StringBuilder text : texts) {
            text.setLength(0);
            text.append("OVERWRITTEN");
        }
        assertThat(original.clOrdId().toString()).isEqualTo("OVERWRITTEN");
        assertThat(values(OeCancelRejectView.class, copy)).as("the copy holds its own texts").isEqualTo(before);
        original.set("NONE", null, null, OeOrdStatus.REJECTED, false, 0, null);
        assertThat(values(OeCancelRejectView.class, copy)).as("and its own values").isEqualTo(before);
        assertThat(values(OeCancelRejectView.class, original.copy())).as("a view with no ids and no text")
                .isEqualTo(values(OeCancelRejectView.class, original))
                .containsEntry("hasClOrdId", "false").containsEntry("hasText", "false").containsEntry("text", "");
    }

    /// A view with every value set to something that an empty view does not have.
    private static MutableOeExecReportView filled(final StringBuilder[] texts) {
        MutableOeExecReportView view = new MutableOeExecReportView();
        view.orderId(77L);
        view.execId(texts[0]);
        view.execType(OeExecType.TRADE);
        view.ordStatus(OeOrdStatus.PARTIALLY_FILLED);
        view.clOrdId(texts[1]);
        view.origClOrdId(texts[2]);
        view.execRefId(5L);
        view.instrumentReference(new InstrumentReference("CS", "US0378331005", null, null, null, null, "USD"));
        view.symbol(texts[3]);
        view.side(OeSide.SELL, 2);
        view.throttleStatus(1);
        view.throttleInst(2);
        view.orderDetails(2, 1_000L, 6, 1_700_000_000_000L);
        view.price(10_100L);
        view.stopPx(9_900L);
        view.expireDate(texts[4]);
        view.cumQty(300L);
        view.leavesQty(700L);
        view.avgPx(10_050L);
        view.fill(10_075L, 100L);
        view.tradeReportId(42L);
        view.tradeIncarnation(0xA1L);
        view.account(texts[5]);
        view.execInstFlags(OeExecInsts.flag(OeExecInst.ALL_OR_NONE));
        view.peg((byte) 1, -5, 10_200L);
        view.text(texts[6]);
        view.ordRejReason(99);
        view.massStatusReqId(texts[7]);
        return view;
    }

    private static StringBuilder[] texts(final String... values) {
        StringBuilder[] texts = new StringBuilder[values.length];
        for (int i = 0; i < values.length; i++) {
            texts[i] = new StringBuilder(values[i]);
        }
        return texts;
    }

    /// Every value that a view's interface gives, by its getter's name, as text.
    private static <T> Map<String, String> values(final Class<T> type, final T view)
            throws ReflectiveOperationException {
        Map<String, String> values = new TreeMap<>();
        for (final Method getter : type.getMethods()) {
            if (getter.getParameterCount() == 0) {
                values.put(getter.getName(), String.valueOf(getter.invoke(view)));
            } else {
                for (final OeExecInst instruction : OeExecInst.values()) {
                    values.put(getter.getName() + "(" + instruction + ")",
                            String.valueOf(getter.invoke(view, instruction)));
                }
            }
        }
        return values;
    }
}
