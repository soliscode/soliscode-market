/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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
    @DisplayName("T-0513: a cancel reject sent again is marked as a possible resend on a FIX session; a sink "
            + "with no such mark sends it as any other")
    void aCancelRejectSentAgain() {
        OeCancelRejectView reject = mock(OeCancelRejectView.class);
        when(sender.sendOrderCancelReject(session, reject, true)).thenReturn(7L);

        assertThat(sink.cancelRejectAgain(reject, 0, 85L)).isEqualTo(7L);
        verify(sender).sendOrderCancelReject(session, reject, true);
        verify(sender, never()).sendOrderCancelReject(session, reject);

        OrderEntrySink plain = mock(OrderEntrySink.class);
        when(plain.cancelRejectAgain(reject, 1, 9L)).thenCallRealMethod();
        when(plain.cancelReject(reject, 1, 9L)).thenReturn(3L);
        assertThat(plain.cancelRejectAgain(reject, 1, 9L)).isEqualTo(3L);
        verify(plain).cancelReject(reject, 1, 9L);
    }

    @Test
    @DisplayName("a mass cancel's report goes through the dialect's sender, and a refused send is returned")
    void massCancelReportsGoThroughTheSender() {
        OeMassCancelReportView report = mock(OeMassCancelReportView.class);
        when(sender.sendMassCancelReport(session, report)).thenReturn(5L, -1L, OeOutboundSender.ENCODE_FAILED);

        for (final long result : new long[] {5L, -1L, OeOutboundSender.ENCODE_FAILED}) {
            assertThat(sink.massCancelReport(report, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION))
                    .isEqualTo(result);
        }
    }

    @Test
    @DisplayName("T-0487: a mass cancel's report that throws is not sent, and throws nothing, so that the cancels go")
    void aMassCancelReportThatThrows() {
        OeMassCancelReportView report = mock(OeMassCancelReportView.class);
        when(sender.sendMassCancelReport(session, report)).thenThrow(new IllegalStateException("cannot encode"));

        assertThat(sink.massCancelReport(report, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION))
                .isEqualTo(OeOutboundSender.ENCODE_FAILED).isNotEqualTo(OrderEntrySink.NOT_STORED);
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
}
