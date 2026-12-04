/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeRejectView;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.TestDialects;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0181 (Feature 040 Rule NEG-3): [OeOutboundSender] frames each session's messages in the
/// session's dialect, and a session with no binding in the default.
@Tag("unit")
class OeOutboundSenderDialectTest {

    private static final List<OeFixFormatPlugin> PLUGINS = List.of(TestDialects.standard(), TestDialects.fixt());

    private final OeSessionDialects dialects = dialects();
    private final OeOutboundSender sender = new OeOutboundSender(dialects);

    private static OeSessionDialects dialects() {
        Map<String, DialectIdentity> identities = new HashMap<>();
        PLUGINS.forEach(p -> identities.put(p.manifest().formatId(), DialectIdentity.of(p.manifest())));
        SessionDialectResolver resolver = new SessionDialectResolver(Map.of("FIXTCLIENT", TestDialects.FIXT),
                id -> Optional.ofNullable(identities.get(id)), TestDialects.STANDARD);
        return new OeSessionDialects(PLUGINS, TestDialects.STANDARD, resolver, true,
                OeSessionSetup.byVersion("FIX.4.4"),
                new Fix44OeStandardPlugin());
    }

    @Test
    @DisplayName("a FIXT.1.1 session's reject is framed 8=FIXT.1.1 with its ApplVerID; a FIX 4.4 one's is not")
    void eachSessionIsFramedInItsDialect() {
        AtomicReference<String> fixtFrame = new AtomicReference<>();
        AtomicReference<String> fix44Frame = new AtomicReference<>();
        Session fixt = session(1L, "FIXTCLIENT", fixtFrame);
        Session fix44 = session(2L, "ANYONE", fix44Frame);
        dialects.onAcquired(1L, "FIXTCLIENT", 50L, "FIXT.1.1");

        assertThat(sender.sendBusinessReject(fixt, reject())).isPositive();
        assertThat(sender.sendBusinessReject(fix44, reject())).isPositive();

        assertThat(fixtFrame.get()).startsWith("8=FIXT.1.1|").contains("|1128=9|").contains("|35=j|");
        assertThat(fix44Frame.get()).startsWith("8=FIX.4.4|").doesNotContain("1128=").contains("|35=j|");
    }

    @Test
    @DisplayName("a reject sent in a named dialect ignores the session's binding: a drop-copy session's")
    void aRejectInANamedDialectIgnoresTheBinding() {
        AtomicReference<String> frame = new AtomicReference<>();
        Session dropCopy = session(1L, "DC1", frame);
        dialects.onAcquired(1L, "FIXTCLIENT", 51L, "FIXT.1.1");

        sender.sendBusinessReject(dropCopy, reject(), dialects.dropCopyDialect());

        assertThat(frame.get()).startsWith("8=FIX.4.4|");
        assertThat(sender.dialects()).isSameAs(dialects);
    }

    @Test
    @DisplayName("T-0182: nothing is sent on a refused session, a drop-copy session with its id is not affected, "
            + "and no send's result is a storing sink's refusal")
    void nothingIsSentOnARefusedSession() {
        AtomicReference<String> frame = new AtomicReference<>();
        Session refused = session(1L, "FIXTCLIENT", frame);
        assertThat(dialects.onAcquired(1L, "FIXTCLIENT", 52L, "FIX.4.4")).isNotNull();

        assertThat(sender.sendExecutionReport(refused, mock(OeExecReportView.class)))
                .isEqualTo(OeOutboundSender.SESSION_REFUSED);
        assertThat(sender.sendExecutionReport(refused, mock(OeExecReportView.class), true))
                .isEqualTo(OeOutboundSender.SESSION_REFUSED);
        assertThat(sender.sendOrderCancelReject(refused, mock(OeCancelRejectView.class)))
                .isEqualTo(OeOutboundSender.SESSION_REFUSED);
        assertThat(sender.sendBusinessReject(refused, reject())).isEqualTo(OeOutboundSender.SESSION_REFUSED);
        assertThat(sender.sendMassCancelReport(refused, mock(OeMassCancelReportView.class)))
                .isEqualTo(OeOutboundSender.SESSION_REFUSED);
        assertThat(frame.get()).isNull();

        assertThat(sender.sendBusinessReject(session(1L, "DC1", frame), reject(), dialects.dropCopyDialect()))
                .isPositive();
        assertThat(frame.get()).startsWith("8=FIX.4.4|");
        assertThat(OeOutboundSender.SESSION_REFUSED).isNegative().isNotEqualTo(OeOutboundSender.ENCODE_FAILED)
                .isNotEqualTo(OrderEntrySink.NOT_STORED);
    }

    @Test
    @DisplayName("T-0513: a cancel reject or a report sent again is marked PossResend=Y, and the message after "
            + "it is not")
    void aMessageSentAgainIsMarkedPossResend() {
        AtomicReference<String> frame = new AtomicReference<>();
        Session fix44 = session(2L, "ANYONE", frame);
        MutableOeCancelRejectView cancelReject = new MutableOeCancelRejectView();
        CancelRejects.fill(cancelReject, false, OeCodes.CXL_REJ_TOO_LATE, null, "CXL-1", "ORD-1", "too late");

        assertThat(sender.sendOrderCancelReject(fix44, cancelReject, true)).isPositive();
        assertThat(frame.get()).contains("|35=9|").contains("|97=Y|").contains("|11=CXL-1|");

        assertThat(sender.sendOrderCancelReject(fix44, cancelReject)).isPositive();
        assertThat(frame.get()).contains("|35=9|").doesNotContain("|97=");

        assertThat(sender.sendOrderCancelReject(fix44, cancelReject, false)).isPositive();
        assertThat(frame.get()).doesNotContain("|97=");

        assertThat(sender.sendOrderCancelReject(fix44, cancelReject, true)).isPositive();
        assertThat(sender.sendBusinessReject(fix44, reject())).isPositive();
        assertThat(frame.get()).as("the mark does not stay for the next message").contains("|35=j|")
                .doesNotContain("|97=");
    }

    private static MutableOeRejectView reject() {
        MutableOeRejectView view = new MutableOeRejectView();
        view.set("D", 3, "Unsupported");
        return view;
    }

    private static Session session(final long id, final String remote, final AtomicReference<String> sent) {
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn(remote);
        Session session = mock(Session.class);
        when(session.id()).thenReturn(id);
        when(session.compositeKey()).thenReturn(key);
        when(session.lastSentMsgSeqNum()).thenReturn(4);
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong())).thenAnswer(inv -> {
            DirectBuffer buffer = inv.getArgument(0);
            byte[] bytes = new byte[(int) inv.getArgument(2)];
            buffer.getBytes(inv.getArgument(1), bytes);
            sent.set(new String(bytes, StandardCharsets.US_ASCII).replace('\u0001', '|'));
            return 1L;
        });
        return session;
    }
}
