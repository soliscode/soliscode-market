/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0034 / ADR-034 — unit tests for [MdApplVerIdValidator] (F-038 Rule DIC-4):
/// per-message `ApplVerID (1128)` validation and the `SessionRejectReason=18`
/// session-level `Reject (35=3)` emitted for an unsupported version.
final class MdApplVerIdValidatorTest {

    /// FIXT.1.1 / FIX 5.0 SP2 client bound to the standard FIX 5.0 SP2 plugin
    /// (ApplVerID `9`).
    private static final String FIXT_COMP_ID = "FIXTMD";
    private static final String FIX44_COMP_ID = "MD44";

    private Session session;
    private CompositeKey compositeKey;
    private MdApplVerIdValidator validator;

    @BeforeEach
    void setUp() {
        session = mock(Session.class);
        compositeKey = mock(CompositeKey.class);
        when(compositeKey.localCompId()).thenReturn("MARKET");
        when(compositeKey.remoteCompId()).thenReturn(FIXT_COMP_ID);
        when(session.compositeKey()).thenReturn(compositeKey);
        when(session.isActive()).thenReturn(true);
        when(session.id()).thenReturn(7L);
        when(session.lastReceivedMsgSeqNum()).thenReturn(11);
        when(session.lastSentMsgSeqNum()).thenReturn(20);
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong()))
                .thenReturn(1024L);

        final Map<String, String> compToFormat = Map.of(
                FIXT_COMP_ID, "fix.5.0sp2.standard",
                FIX44_COMP_ID, "fix.4.4.standard");
        final Map<String, Optional<String>> applVerIdByFormat = Map.of(
                "fix.5.0sp2.standard", Optional.of("9"),
                "fix.4.4.standard", Optional.<String>empty());
        validator = new MdApplVerIdValidator(
                compId -> Optional.ofNullable(compToFormat.get(compId)),
                formatId -> applVerIdByFormat.getOrDefault(formatId, Optional.empty()));
    }

    @Test
    void absentApplVerIdIsAccepted() {
        assertThat(validator.validate(session, new byte[0], 0)).isTrue();
        verify(session, never()).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());
    }

    @Test
    void matchingApplVerIdIsAccepted() {
        final byte[] nine = "9".getBytes(StandardCharsets.US_ASCII);
        assertThat(validator.validate(session, nine, nine.length)).isTrue();
        verify(session, never()).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());
    }

    @Test
    void nonFixtSessionIsNeverRejected() {
        // A FIX 4.4 session (no manifest ApplVerID) is out of scope for DIC-4 —
        // SessionRejectReason=18 is FIXT.1.1-only. Even a stray 1128 is ignored.
        when(compositeKey.remoteCompId()).thenReturn(FIX44_COMP_ID);
        final byte[] eight = "8".getBytes(StandardCharsets.US_ASCII);
        assertThat(validator.validate(session, eight, eight.length)).isTrue();
        verify(session, never()).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());
    }

    @Test
    void unboundSessionIsAccepted() {
        when(compositeKey.remoteCompId()).thenReturn("UNKNOWN");
        final byte[] nine = "9".getBytes(StandardCharsets.US_ASCII);
        assertThat(validator.validate(session, nine, nine.length)).isTrue();
        verify(session, never()).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());
    }

    @Test
    void unsupportedApplVerIdEmitsReject35With373Reason18() {
        // Per-message ApplVerID '7' (FIX 5.0, not the session's supported '9').
        final byte[] seven = "7".getBytes(StandardCharsets.US_ASCII);

        final boolean accepted = validator.validate(session, seven, seven.length);

        assertThat(accepted).as("unsupported per-message ApplVerID is rejected").isFalse();

        final ArgumentCaptor<DirectBuffer> bufCap = ArgumentCaptor.forClass(DirectBuffer.class);
        final ArgumentCaptor<Integer> offCap = ArgumentCaptor.forClass(Integer.class);
        final ArgumentCaptor<Integer> lenCap = ArgumentCaptor.forClass(Integer.class);
        final ArgumentCaptor<Long> typeCap = ArgumentCaptor.forClass(Long.class);
        verify(session).trySend(bufCap.capture(), offCap.capture(), lenCap.capture(),
                anyInt(), typeCap.capture());

        final byte[] out = new byte[lenCap.getValue()];
        bufCap.getValue().getBytes(offCap.getValue(), out);
        final String wire = new String(out, StandardCharsets.US_ASCII);
        final char soh = (char) 0x01;
        assertThat(wire).startsWith("8=FIXT.1.1" + soh);
        assertThat(wire).contains(soh + "35=3" + soh);
        assertThat(wire).contains(soh + "373=18" + soh);
        assertThat(wire).contains(soh + "371=1128" + soh);
        // RefSeqNum (45) echoes the inbound MsgSeqNum.
        assertThat(wire).contains(soh + "45=11" + soh);
        // Reject framed as FIXT.1.1 carries the session's supported ApplVerID.
        assertThat(wire).contains(soh + "1128=9" + soh);
        assertThat(typeCap.getValue()).as("messageType = ASCII '3'").isEqualTo((long) '3');
    }

    @Test
    void unsupportedApplVerIdOnAnInactiveSessionIsDroppedWithNoReject() {
        when(session.isActive()).thenReturn(false);
        final byte[] seven = "7".getBytes(StandardCharsets.US_ASCII);

        assertThat(validator.validate(session, seven, seven.length)).isFalse();

        verify(session, never()).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());
    }

    @Test
    void aRejectRefusedByThePublicationIsSentOnceAndTheMessageStillDropped() {
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong()))
                .thenReturn(io.aeron.Publication.NOT_CONNECTED);
        final byte[] seven = "7".getBytes(StandardCharsets.US_ASCII);

        assertThat(validator.validate(session, seven, seven.length)).isFalse();

        verify(session, times(1)).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());
    }
}
