/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.session.OrderEntryCoreFixture.RecordingRejects;
import com.soliscode.market.session.artiogen.builder.OrderMassCancelRequestEncoder;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0487: a FIX 4.4 mass cancel with `Side (54)` cancels that side's orders only, and one that
/// cannot be done is answered. Each request is a real message, read by the FIX 4.4 dialect.
@Tag("unit")
class MassCancelSideTest {

    private static final int BUY = 0;
    private static final int SELL = 1;

    /// A session number of an earlier process, which a recovered order keeps.
    private static final int EARLIER_SESSION = 99;

    @ParameterizedTest(name = "530={0}, 54={1}")
    @CsvSource({"1, 1", "1, 2", "7, 1", "7, 2"})
    @DisplayName("a request for one side leaves the other side's orders open, recovered orders included")
    void oneSideOnly(final char type, final char side) {
        OrderEntryCoreFixture f = seeded(MassCancelTotalAffectedSemantics.DISPATCHED);
        f.fix(request(type, type == '1' ? "AAPL" : null, side), new RecordingRejects());

        // 900 and 902 are buys, 901 and 903 sells; 902 and 903 are recovered
        long first = side == '1' ? 900L : 901L;
        assertThat(f.commands()).containsExactlyInAnyOrder("cancel 1 1 " + first, "dispatched 2 " + first,
                "cancel 1 1 " + (first + 2), "dispatched 2 " + (first + 2));
        assertThat(f.reports()).containsExactly("mass cancel M1 " + type + " " + type + " 2 - ");
    }

    @Test
    @DisplayName("under CONFIRMED the report waits for, and counts, the requested side's cancels only")
    void confirmedCountsOneSide() {
        OrderEntryCoreFixture f = seeded(MassCancelTotalAffectedSemantics.CONFIRMED);
        f.fix(request('7', null, '1'), new RecordingRejects());

        assertThat(f.reports()).isEmpty();
        f.confirmCancel(900L);
        assertThat(f.reports()).isEmpty();
        f.confirmCancel(902L);
        assertThat(f.reports()).containsExactly("mass cancel M1 7 7 2 - ");
    }

    @ParameterizedTest
    @EnumSource(MassCancelTotalAffectedSemantics.class)
    @DisplayName("a request with no side still cancels both sides")
    void noSideCancelsBoth(final MassCancelTotalAffectedSemantics semantics) {
        OrderEntryCoreFixture f = seeded(semantics);
        f.fix(request('7', null, null), new RecordingRejects());

        assertThat(f.commands()).contains("cancel 1 1 900", "cancel 1 1 901", "cancel 1 1 902", "cancel 1 1 903");
    }

    @ParameterizedTest(name = "530={0}, 55={1}")
    @CsvSource({"1, ", "1, ZZZZ", "5, AAPL"})
    @DisplayName("a request with no instrument, an unknown one or an unsupported type gets one report, and cancels "
            + "nothing")
    void everyRequestIsAnswered(final char type, final @Nullable String symbol) {
        OrderEntryCoreFixture f = seeded(MassCancelTotalAffectedSemantics.DISPATCHED);
        f.fix(request(type, symbol, null), new RecordingRejects());

        assertThat(f.commands()).isEmpty();
        assertThat(f.reports()).hasSize(1);
        assertThat(f.reports().getFirst()).startsWith("mass cancel M1 " + type + " ");
    }

    @ParameterizedTest
    @CsvSource({"1, true", "7, true", "7, false"})
    @DisplayName("a view is read only during its callback: a plugin that clears its view then cannot widen the request")
    void aViewIsReadOnlyDuringItsCallback(final char type, final boolean named) {
        OeMassCancelView view = mock(OeMassCancelView.class);
        OeFixFormatPlugin dialect = mock(OeFixFormatPlugin.class);
        when(dialect.manifest()).thenReturn(new Fix44OeStandardPlugin().manifest());
        when(dialect.decodeApplicationMessage(anyLong(), any(), anyInt(), anyInt(), any())).thenAnswer(call -> {
            show(view, "M1", OeMassCancelRequestType.of(String.valueOf(type)), OeMassCancelSide.of(OeSide.BUY),
                    named ? "AAPL" : "");
            call.<OeRequestSink>getArgument(4).onMassCancel(view);
            show(view, "CLEARED", OeMassCancelRequestType.of("7"), OeMassCancelSide.ABSENT, "");
            return true;
        });
        OrderEntryCoreFixture f = seeded(MassCancelTotalAffectedSemantics.DISPATCHED);
        f.dialect(dialect);
        f.seedOrder(904L, "O904", "UST10Y", 100L); // a buy
        f.rawMassCancel("35=q|", new RecordingRejects());

        List<String> expected = new ArrayList<>(List.of("dispatched 2 900", "dispatched 2 902"));
        if (!named) {
            expected.add("dispatched 2 904");
        }
        assertThat(f.commands().stream().filter(c -> c.startsWith("dispatched ")).toList())
                .containsExactlyInAnyOrderElementsOf(expected);
        assertThat(f.reports()).containsExactly("mass cancel M1 " + type + " " + type + " " + expected.size()
                + " - ");
    }

    private static void show(final OeMassCancelView view, final String clOrdId, final OeMassCancelRequestType type,
            final OeMassCancelSide side, final String symbol) {
        doReturn(clOrdId).when(view).clOrdId();
        doReturn(type).when(view).massCancelRequestType();
        doReturn(side).when(view).side();
        doReturn(!symbol.isEmpty()).when(view).hasSymbol();
        doReturn(symbol).when(view).symbol();
        doReturn("").when(view).securityId();
        doReturn("").when(view).securityIdSource();
    }

    private static OrderEntryCoreFixture seeded(final MassCancelTotalAffectedSemantics semantics) {
        OrderEntryCoreFixture f = new OrderEntryCoreFixture(new SessionRegistry(), semantics);
        seed(f, 900L, OrderEntryCoreFixture.SESSION_ID, BUY);
        seed(f, 901L, OrderEntryCoreFixture.SESSION_ID, SELL);
        seed(f, 902L, EARLIER_SESSION, BUY);
        seed(f, 903L, EARLIER_SESSION, SELL);
        return f;
    }

    private static void seed(final OrderEntryCoreFixture f, final long orderId, final int sessionId, final int side) {
        OrderContext order = new OrderContext(orderId, "O" + orderId, 1, sessionId, side, 2, 0, 10_000L, 100L, 0L, 0L,
                0, OrderEntryCoreFixture.FIRM, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        f.store().put(new MutableOrderContext(order, "AAPL", null, OrderEntryCoreFixture.COMP_ID));
    }

    private static OrderMassCancelRequestEncoder request(final char type, final @Nullable String symbol,
            final @Nullable Character side) {
        OrderMassCancelRequestEncoder request = new OrderMassCancelRequestEncoder();
        request.clOrdID("M1");
        request.massCancelRequestType(type);
        if (symbol != null) {
            request.instrument().symbol(symbol);
        }
        if (side != null) {
            request.side(side.charValue());
        }
        request.transactTime("20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII));
        return request;
    }
}
