/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeRejectView;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0425: the rejects [OeRejectSender] builds from what the inbound message carried: an
/// ExecutionReport reject echoing the order's identifiers, an OrderCancelReject, and a
/// BusinessMessageReject when a cancel lacks an id it needs.
@Tag("unit")
class OeRejectSenderTest {

    private final OeOutboundSender oe = mock(OeOutboundSender.class);
    private final OeRejectSender sender = new OeRejectSender(oe);
    private final Session session = session();

    @Test
    @DisplayName("an order reject echoes the order's ClOrdID, Symbol, Side and Text with its reason code")
    void anOrderRejectEchoesTheOrdersFields() {
        InboundOrderContext ctx = new InboundOrderContext();
        ctx.clOrdId = "C-1";
        ctx.symbol = "AAPL";
        ctx.side = '2';

        sender.sendOrderReject(session, 77L, 3, "Too big", ctx);

        OeExecReportView er = sentReport();
        assertThat(er.orderId()).isEqualTo(77L);
        assertThat(er.execType()).isEqualTo(OeExecType.REJECTED);
        assertThat(er.ordStatus()).isEqualTo(OeOrdStatus.REJECTED);
        assertThat(er.clOrdId().toString()).isEqualTo("C-1");
        assertThat(er.symbol().toString()).isEqualTo("AAPL");
        assertThat(er.side()).isEqualTo(OeSide.SELL);
        assertThat(er.rawSide()).isEqualTo(2);
        assertThat(er.text().toString()).isEqualTo("Too big");
        assertThat(er.ordRejReason()).isEqualTo(3);
    }

    @Test
    @DisplayName("a drop-copy session's business reject is sent in drop copy's own dialect")
    void aDropCopySessionsBusinessRejectIsSentInItsOwnDialect() {
        OeSessionDialects dialects = OeSessionDialects.single(new Fix44OeStandardPlugin());
        when(oe.dialects()).thenReturn(dialects);
        when(oe.sendBusinessReject(any(), any(), any())).thenReturn(-1L); // backpressure: logged only

        sender.sendDropCopyBusinessMessageReject(session, 'D', "Not on drop copy");

        ArgumentCaptor<OeRejectView> reject = ArgumentCaptor.forClass(OeRejectView.class);
        verify(oe).sendBusinessReject(org.mockito.ArgumentMatchers.eq(session), reject.capture(),
                org.mockito.ArgumentMatchers.same(dialects.dropCopyDialect()));
        assertThat(reject.getValue().refMsgType().toString()).isEqualTo("D");
        assertThat(reject.getValue().businessRejectReason()).isEqualTo(3);
        assertThat(reject.getValue().text().toString()).isEqualTo("Not on drop copy");
    }

    @Test
    @DisplayName("an order reject for a message with no ids or side has none and no Text")
    void anOrderRejectForAMessageWithNoIdsOrSideHasNoneAndNoText() {
        when(oe.sendExecutionReport(any(), any())).thenReturn(-1L); // backpressure: logged only

        sender.sendOrderReject(session, 78L, 0, "", new InboundOrderContext());

        OeExecReportView er = sentReport();
        assertThat(er.hasClOrdId()).isFalse();
        assertThat(er.hasSymbol()).isFalse();
        assertThat(er.side()).isEqualTo(OeSide.UNKNOWN);
        assertThat(er.rawSide()).as("the dialect chooses what to write").isZero();
        assertThat(er.hasText()).isFalse();
        assertThat(er.ordRejReason()).isZero();
    }

    @Test
    @DisplayName("a failure sending an order reject is not thrown to the caller")
    void aFailureSendingAnOrderRejectIsNotThrown() {
        when(oe.sendExecutionReport(any(), any())).thenThrow(new IllegalStateException("down"));
        assertThatCode(() -> sender.sendOrderReject(session, 79L, 0, "x", new InboundOrderContext()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a cancel/replace reject carries both ids and its reason code")
    void aCancelReplaceRejectCarriesBothIds() {
        InboundOrderContext ctx = new InboundOrderContext();
        ctx.clOrdId = "R-2";
        ctx.origClOrdId = "C-2";
        when(oe.sendOrderCancelReject(any(), any())).thenReturn(-1L);

        sender.sendCancelReject(session, 'G', OeCodes.CXL_REJ_TOO_LATE, order(), "Order already terminal", ctx);

        ArgumentCaptor<OeCancelRejectView> view = ArgumentCaptor.forClass(OeCancelRejectView.class);
        verify(oe).sendOrderCancelReject(any(), view.capture());
        assertThat(view.getValue().clOrdId().toString()).isEqualTo("R-2");
        assertThat(view.getValue().origClOrdId().toString()).isEqualTo("C-2");
        assertThat(view.getValue().responseToCancel()).as("a cancel/replace").isFalse();
        assertThat(view.getValue().cancelRejectReason()).isEqualTo(OeCodes.CXL_REJ_TOO_LATE);
        assertThat(view.getValue().text().toString()).isEqualTo("Order already terminal");
    }

    @Test
    @DisplayName("a cancel lacking OrigClOrdID is answered with a BusinessMessageReject naming it")
    void aCancelLackingOrigClOrdIdIsAnsweredWithABusinessReject() {
        InboundOrderContext ctx = new InboundOrderContext();
        ctx.clOrdId = "X-3";

        sender.sendCancelReject(session, 'F', OeCodes.CXL_REJ_OTHER, null, "Unknown order", ctx);

        ArgumentCaptor<OeRejectView> view = ArgumentCaptor.forClass(OeRejectView.class);
        verify(oe).sendBusinessReject(any(), view.capture());
        assertThat(view.getValue().refMsgType().toString()).isEqualTo("F");
        assertThat(view.getValue().businessRejectReason()).isEqualTo(5);
        assertThat(view.getValue().text().toString())
                .isEqualTo("OrigClOrdID (41) is required; request rejected: Unknown order");
        verify(oe, never()).sendOrderCancelReject(any(), any());
    }

    @Test
    @DisplayName("an empty ClOrdID or OrigClOrdID is missing too")
    void anEmptyIdIsMissingToo() {
        InboundOrderContext replace = new InboundOrderContext();
        replace.clOrdId = "";
        replace.origClOrdId = "C-5";
        sender.sendCancelReject(session, 'G', OeCodes.CXL_REJ_OTHER, null, "Bad", replace);
        InboundOrderContext cancel = new InboundOrderContext();
        cancel.clOrdId = "X-5";
        cancel.origClOrdId = "";
        sender.sendCancelReject(session, 'F', OeCodes.CXL_REJ_OTHER, null, "Bad", cancel);

        ArgumentCaptor<OeRejectView> view = ArgumentCaptor.forClass(OeRejectView.class);
        verify(oe, org.mockito.Mockito.times(2)).sendBusinessReject(any(), view.capture());
        assertThat(view.getAllValues().get(0).refMsgType().toString()).isEqualTo("G");
        assertThat(view.getAllValues().get(0).text().toString())
                .isEqualTo("ClOrdID (11) is required; request rejected: Bad");
        assertThat(view.getAllValues().get(1).text().toString())
                .isEqualTo("OrigClOrdID (41) is required; request rejected: Bad");
    }

    @Test
    @DisplayName("a cancel reject sent is not retried")
    void aCancelRejectSentIsNotRetried() {
        InboundOrderContext ctx = new InboundOrderContext();
        ctx.clOrdId = "X-6";
        ctx.origClOrdId = "C-6";
        when(oe.sendOrderCancelReject(any(), any())).thenReturn(10L);

        sender.sendCancelReject(session, 'F', OeCodes.CXL_REJ_UNKNOWN_ORDER, null, "Unknown", ctx);

        ArgumentCaptor<OeCancelRejectView> view = ArgumentCaptor.forClass(OeCancelRejectView.class);
        verify(oe).sendOrderCancelReject(any(), view.capture());
        assertThat(view.getValue().responseToCancel()).isTrue();
        assertThat(view.getValue().cancelRejectReason()).isEqualTo(OeCodes.CXL_REJ_UNKNOWN_ORDER);
    }

    @Test
    @DisplayName("another message lacking an id gets nothing, and a failure sending is not thrown")
    void anotherMessageLackingAnIdGetsNothing() {
        sender.sendCancelReject(session, 'q', OeCodes.CXL_REJ_OTHER, null, "Unknown", new InboundOrderContext());
        verify(oe, never()).sendBusinessReject(any(), any());
        verify(oe, never()).sendOrderCancelReject(any(), any());

        InboundOrderContext ctx = new InboundOrderContext();
        ctx.clOrdId = "R-4";
        ctx.origClOrdId = "C-4";
        when(oe.sendOrderCancelReject(any(), any())).thenThrow(new IllegalStateException("down"));
        assertThatCode(() -> sender.sendCancelReject(session, 'F', OeCodes.CXL_REJ_OTHER, null, "x", ctx))
                .doesNotThrowAnyException();
    }

    private OeExecReportView sentReport() {
        ArgumentCaptor<OeExecReportView> view = ArgumentCaptor.forClass(OeExecReportView.class);
        verify(oe).sendExecutionReport(any(), view.capture());
        return view.getValue();
    }

    private static MutableOrderContext order() {
        return new MutableOrderContext(new OrderContext(5L, "C-2", 1, 1, 0, 0, 0, 10_000L, 100L, 0L, 0L, 0, 0,
                0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", null);
    }

    private static Session session() {
        Session session = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(session.compositeKey()).thenReturn(key);
        return session;
    }
}
