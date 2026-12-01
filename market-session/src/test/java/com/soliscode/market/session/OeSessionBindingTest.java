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

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.TestDialects;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/// T-0181 (Feature 040 Rules NEG-3, NEG-4, DEC-4, design §6.1): which sessions [OeSessionBinding]
/// binds (the order-entry library's only), and what a session's dialect refuses.
@Tag("unit")
class OeSessionBindingTest {

    private static final List<OeFixFormatPlugin> PLUGINS = List.of(TestDialects.standard(), TestDialects.other44(),
            TestDialects.fixt());

    private final OeSessionDialects dialects = dialects();
    private final OeSessionBinding binding = new OeSessionBinding(dialects);

    private static OeSessionDialects dialects() {
        Map<String, DialectIdentity> identities = new HashMap<>();
        PLUGINS.forEach(p -> identities.put(p.manifest().formatId(), DialectIdentity.of(p.manifest())));
        SessionDialectResolver resolver = new SessionDialectResolver(
                Map.of("MAPPED", TestDialects.OTHER_44, "FIXTCLIENT", TestDialects.FIXT),
                id -> Optional.ofNullable(identities.get(id)), TestDialects.STANDARD);
        return new OeSessionDialects(PLUGINS, TestDialects.STANDARD, resolver, true,
                OeSessionSetup.byVersion("FIX.4.4"),
                new Fix44OeStandardPlugin());
    }

    private static Session session(final long id, final String remote, final long connectionId,
            final String beginString) {
        Session session = mock(Session.class);
        when(session.id()).thenReturn(id);
        when(session.connectionId()).thenReturn(connectionId);
        when(session.beginString()).thenReturn(beginString);
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn(remote);
        when(key.localLocationId()).thenReturn(beginString);
        when(session.compositeKey()).thenReturn(key);
        return session;
    }

    @Test
    @DisplayName("a session the order-entry library hands over is bound to its Logon's dialect")
    void aSessionTheOrderEntryLibraryHandsOverIsBound() {
        dialects.onLogon("MAPPED", "FIX.4.4", null, 40L);
        Session session = session(1L, "MAPPED", 40L, "FIX.4.4");

        binding.acquiring(session);

        assertThat(binding.onAcquired(session)).isNull();
        assertThat(dialects.forSession(1L).formatId()).isEqualTo(TestDialects.OTHER_44);
    }

    @Test
    @DisplayName("a drop-copy session with an order-entry session's id leaves its binding alone")
    void aDropCopySessionWithAnOrderEntrySessionsIdLeavesItsBindingAlone() {
        dialects.onLogon("MAPPED", "FIX.4.4", null, 41L);
        Session orderEntry = session(2L, "MAPPED", 41L, "FIX.4.4");
        binding.acquiring(orderEntry);
        binding.onAcquired(orderEntry);
        Session dropCopy = session(2L, "DC1", 41L, "FIX.4.4");

        assertThat(binding.onAcquired(dropCopy)).isNull();
        binding.onSessionStart(dropCopy);
        assertThat(binding.onEarlyMessage(dropCopy, false)).isNull();

        assertThat(dialects.forSession(2L).formatId()).isEqualTo(TestDialects.OTHER_44);
    }

    @Test
    @DisplayName("a session no library marked, with a message from another library, is not bound")
    void anUnmarkedSessionIsNotBound() {
        Session session = session(3L, "MAPPED", 42L, "FIX.4.4");

        assertThat(binding.onAcquired(session)).isNull();
        assertThat(binding.onEarlyMessage(session, false)).isNull();

        assertThat(dialects.forSession(3L)).isSameAs(dialects.defaultDialect());
    }

    @Test
    @DisplayName("a message before the hand-over binds the Logon's dialect, if it came from the order-entry library")
    void aMessageBeforeTheHandOverBindsTheLogonsDialect() {
        dialects.onLogon("MAPPED", "FIX.4.4", null, 43L);
        Session session = session(4L, "MAPPED", 43L, "FIX.4.4");

        assertThat(binding.onEarlyMessage(session, true)).isNull();

        assertThat(dialects.forSession(4L).formatId()).isEqualTo(TestDialects.OTHER_44);
    }

    @Test
    @DisplayName("a Logon reaching a marked session already held takes its record")
    void aLogonReachingAMarkedSessionTakesItsRecord() {
        Session session = session(5L, "ANYONE", 44L, "FIX.4.4");
        binding.acquiring(session);
        binding.onAcquired(session);
        // The CompID's record of a Logon on this connection, naming another dialect than rule 3 bound.
        OeSessionDialects mapped = dialects();
        OeSessionBinding other = new OeSessionBinding(mapped);
        Session held = session(5L, "MAPPED", 45L, "FIX.4.4");
        other.acquiring(held);
        other.onAcquired(held);
        mapped.onLogon("ANYONE", "FIX.4.4", null, 45L);

        other.onSessionStart(held);

        assertThat(mapped.forSession(5L).formatId()).isEqualTo(TestDialects.STANDARD);
    }

    @Test
    @DisplayName("an order-entry message the session's dialect does not decode is refused with a 35=j")
    void anOrderEntryMessageTheDialectDoesNotDecodeIsRefused() {
        dialects.onLogon("MAPPED", "FIX.4.4", null, 46L);
        Session session = session(6L, "MAPPED", 46L, "FIX.4.4");
        binding.acquiring(session);
        binding.onAcquired(session);
        OeRejectSender rejects = mock(OeRejectSender.class);

        assertThat(binding.refuses(session, 'q', "q", new InboundOrderContext(), rejects)).isTrue();
        assertThat(binding.refuses(session, 'D', "D", new InboundOrderContext(), rejects)).isFalse();
        assertThat(binding.refuses(session, 'V', "V", new InboundOrderContext(), rejects))
                .as("not a dialect's message").isFalse();

        verify(rejects).sendBusinessMessageReject(session, "q", "Unsupported message type for dialect test.fix.4.4.oe");
    }

    @Test
    @DisplayName("on a FIXT.1.1 session an ApplVerID other than the dialect's is a session reject 373=18")
    void onAFixtSessionAnotherApplVerIdIsASessionReject() {
        Session session = session(7L, "FIXTCLIENT", 47L, "FIXT.1.1");
        binding.acquiring(session);
        binding.onAcquired(session);
        assertThat(dialects.forSession(7L).isFixt()).isTrue();
        AtomicReference<String> sent = new AtomicReference<>();
        when(session.lastReceivedMsgSeqNum()).thenReturn(12);
        when(session.lastSentMsgSeqNum()).thenReturn(3);
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong())).thenAnswer(inv -> {
            DirectBuffer buffer = inv.getArgument(0);
            byte[] bytes = new byte[(int) inv.getArgument(2)];
            buffer.getBytes(inv.getArgument(1), bytes);
            sent.set(new String(bytes, StandardCharsets.US_ASCII).replace('\u0001', '|'));
            return 1L;
        });
        OeRejectSender rejects = mock(OeRejectSender.class);

        assertThat(binding.refuses(session, 'D', "D", context("9"), rejects)).as("its own").isFalse();
        assertThat(binding.refuses(session, 'D', "D", context("7"), rejects)).isTrue();

        assertThat(sent.get()).startsWith("8=FIXT.1.1|").contains("|35=3|").contains("|1128=9|")
                .contains("|45=12|371=1128|373=18|58=Unsupported ApplVerID|");

        // A message held after a stall is behind the session's number: the reject names the message's.
        InboundOrderContext held = context("7");
        held.onField(InboundOrderContext.TAG_MSG_SEQ_NUM,
                new MutableAsciiBuffer("9".getBytes(StandardCharsets.US_ASCII)), 0, 1);
        assertThat(binding.refuses(session, 'D', "D", held, rejects)).isTrue();
        assertThat(sent.get()).contains("|45=9|371=1128|");
        verify(rejects, never()).sendBusinessMessageReject(eq(session), any(String.class), any(String.class));
    }

    @Test
    @DisplayName("on a FIX.4.4 session an ApplVerID is not checked")
    void onAFix44SessionAnApplVerIdIsNotChecked() {
        Session session = session(8L, "ANYONE", 48L, "FIX.4.4");

        assertThat(binding.refuses(session, 'D', "D", context("7"), mock(OeRejectSender.class))).isFalse();
        verify(session, never()).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("a refused ApplVerID whose reject cannot be sent is still refused")
    void aRefusedApplVerIdWhoseRejectCannotBeSentIsStillRefused() {
        Session session = session(9L, "FIXTCLIENT", 49L, "FIXT.1.1");
        binding.acquiring(session);
        binding.onAcquired(session);
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong())).thenReturn(-1L);

        assertThat(binding.refuses(session, 'D', "D", context("7"), mock(OeRejectSender.class))).isTrue();
    }

    @Test
    @DisplayName("T-0182: on a refused session every application message is dropped, with no answer")
    void onARefusedSessionEveryMessageIsDropped() {
        Session session = session(10L, "FIXTCLIENT", 50L, "FIX.4.4");
        binding.acquiring(session);
        assertThat(binding.onAcquired(session)).isEqualTo("SESSION_VERSION_MISMATCH: session uses FIX.4.4");
        OeRejectSender rejects = mock(OeRejectSender.class);

        for (final String type : new String[] {"D", "F", "G", "q", "R", "V"}) {
            assertThat(binding.refuses(session, type.charAt(0), type, context("7"), rejects)).as(type).isTrue();
        }

        verifyNoInteractions(rejects);
        verify(session, never()).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("T-0182: an order-entry session's version and key text are its key's, and a drop-copy session's "
            + "are its dictionary's, as before, though they have one id")
    void theVersionIsTheKeysForOrderEntryOnly() {
        Session orderEntry = session(11L, "FIXTCLIENT", 51L, "FIXT.1.1");
        when(orderEntry.beginString()).thenReturn("FIX.4.4");
        Session dropCopy = session(11L, "DC1", 51L, "FIXT.1.1");
        when(dropCopy.beginString()).thenReturn("FIX.4.4");
        binding.acquiring(orderEntry);

        assertThat(binding.onAcquired(orderEntry)).isNull();
        assertThat(binding.onAcquired(dropCopy)).isNull();

        assertThat(dialects.forSession(11L).formatId()).isEqualTo(TestDialects.FIXT);
        assertThat(binding.keyText(orderEntry)).isEqualTo("FIXT.1.1:MARKET->FIXTCLIENT");
        assertThat(binding.keyText(dropCopy)).isEqualTo("FIX.4.4:MARKET->DC1");
    }

    @Test
    @DisplayName("T-0182: a session first seen by a message is the order-entry library's from then on")
    void aSessionFirstSeenByAMessageIsTheOrderEntryLibrarys() {
        Session session = session(12L, "FIXTCLIENT", 52L, "FIXT.1.1");
        when(session.beginString()).thenReturn("FIX.4.4");
        assertThat(binding.onEarlyMessage(session, true)).isNull();
        assertThat(binding.keyText(session)).isEqualTo("FIXT.1.1:MARKET->FIXTCLIENT");
    }

    @Test
    @DisplayName("the dialects' messages are the four order-entry types")
    void theDialectsMessagesAreTheFourOrderEntryTypes() {
        assertThat(OeSessionBinding.isDialectMessage('D')).isTrue();
        assertThat(OeSessionBinding.isDialectMessage('F')).isTrue();
        assertThat(OeSessionBinding.isDialectMessage('G')).isTrue();
        assertThat(OeSessionBinding.isDialectMessage('q')).isTrue();
        assertThat(OeSessionBinding.isDialectMessage('8')).isFalse();
    }

    private static InboundOrderContext context(final String applVerId) {
        InboundOrderContext ctx = new InboundOrderContext();
        ctx.onField(InboundOrderContext.TAG_APPL_VER_ID,
                new MutableAsciiBuffer(applVerId.getBytes(StandardCharsets.US_ASCII)), 0, applVerId.length());
        return ctx;
    }
}
