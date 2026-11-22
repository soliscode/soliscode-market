/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.session.artiogen.builder.OrderMassCancelReportEncoder;
import com.soliscode.market.session.fixoe.MutableOeMassCancelReportView;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Feature 042 design §4.2: a FIX session's sink sends each report at once on its Artio session.
@Tag("unit")
class ArtioSessionSinkTest {

    private final Session session = mock(Session.class, RETURNS_DEEP_STUBS);
    private final OeOutboundSender sender = mock(OeOutboundSender.class);
    private final ArtioSessionSink sink = new ArtioSessionSink(session, sender);

    @Test
    @DisplayName("reports and cancel rejects go through the dialect's sender, whatever their journal origin")
    void reportsGoThroughTheSender() {
        OeExecReportView report = mock(OeExecReportView.class);
        OeCancelRejectView reject = mock(OeCancelRejectView.class);
        when(sender.sendExecutionReport(session, report, true)).thenReturn(10L);
        when(sender.sendOrderCancelReject(session, reject)).thenReturn(-2L);

        assertThat(sink.report(report, true, 3, 99L)).isEqualTo(10L);
        assertThat(sink.cancelReject(reject, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)).isEqualTo(-2L);
        assertThat(sink.isLive()).as("logged on or held offline, Artio takes it").isTrue();
        assertThat(sink.session()).isSameAs(session);
    }

    @Test
    @DisplayName("an accepted mass cancel's report carries its count, response, symbol and the venue clock's time")
    void acceptedMassCancelReport() {
        OrderMassCancelReportEncoder enc = send(new MutableOeMassCancelReportView()
                .accepted("M1", '1', 3, "AAPL", null, 1_767_225_600_123L), 5L);

        assertThat(enc.orderIDAsString()).isEqualTo("NONE");
        assertThat(enc.clOrdIDAsString()).isEqualTo("M1");
        assertThat(enc.massCancelRequestType()).isEqualTo('1');
        assertThat(enc.massCancelResponse()).isEqualTo('1');
        assertThat(enc.totalAffectedOrders()).isEqualTo(3);
        assertThat(enc.hasMassCancelRejectReason()).isFalse();
        assertThat(enc.instrument().symbolAsString()).isEqualTo("AAPL");
        assertThat(enc.hasText()).isFalse();
        assertThat(enc.transactTimeAsString()).isEqualTo("20260101-00:00:00.123");
    }

    @Test
    @DisplayName("a rejected mass cancel's report carries its reason and text, and a refused send is returned")
    void rejectedMassCancelReport() {
        OrderMassCancelReportEncoder enc = send(new MutableOeMassCancelReportView()
                .rejected(null, '7', "99", "Rate limit exceeded", 0L), -1L);

        assertThat(enc.clOrdIDAsString()).isEqualTo("NONE");
        assertThat(enc.massCancelResponse()).isEqualTo('0');
        assertThat(enc.massCancelRejectReasonAsString()).isEqualTo("99");
        assertThat(enc.hasTotalAffectedOrders()).isFalse();
        assertThat(enc.textAsString()).isEqualTo("Rate limit exceeded");
    }

    @Test
    @DisplayName("two sinks of the same Artio session are the same session; another session's are not")
    void identity() {
        when(session.compositeKey().remoteCompId()).thenReturn("CLIENT1");
        Session other = mock(Session.class);
        assertThat(sink.participantCompId()).isEqualTo("CLIENT1");
        assertThat(sink.sameSessionAs(new ArtioSessionSink(session, sender))).isTrue();
        assertThat(sink.sameSessionAs(new ArtioSessionSink(other, sender))).isFalse();
        assertThat(sink.sameSessionAs(mock(OrderEntrySink.class))).isFalse();
        assertThat(sink.wraps(session)).isTrue();
        assertThat(sink).hasToString(String.valueOf(session.compositeKey()));
    }

    @Test
    @DisplayName("the cache keeps one sink per Artio session, and replaces it for a new object of the same id")
    void cache() {
        ArtioSessionSinks sinks = new ArtioSessionSinks(sender);
        when(session.id()).thenReturn(4L);
        Session relogged = mock(Session.class);
        when(relogged.id()).thenReturn(4L);

        assertThat(sinks.of(null)).isNull();
        ArtioSessionSink first = sinks.of(session);
        assertThat(sinks.of(session)).isSameAs(first);
        ArtioSessionSink second = sinks.of(relogged);
        assertThat(second).isNotSameAs(first);
        assertThat(second.wraps(relogged)).isTrue();
        assertThat(sinks.of(relogged)).isSameAs(second);
    }

    private OrderMassCancelReportEncoder send(final MutableOeMassCancelReportView view, final long position) {
        AtomicReference<Encoder> sent = new AtomicReference<>();
        when(session.trySend(any(Encoder.class))).thenAnswer(invocation -> {
            sent.set(invocation.getArgument(0));
            return position;
        });
        assertThat(sink.massCancelReport(view, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION))
                .isEqualTo(position);
        return (OrderMassCancelReportEncoder) sent.get();
    }
}
