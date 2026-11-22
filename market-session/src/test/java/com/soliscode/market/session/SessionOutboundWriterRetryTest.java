/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.aeron.Publication;
import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// ADR 045 — a send the library's publication refuses for a reason that clears is sent again, not
/// lost; one refused for good (the session cannot send) is returned at once, for the caller to
/// route elsewhere.
@Tag("unit")
class SessionOutboundWriterRetryTest {

    @Test
    @DisplayName("a back pressured send is sent again until it goes through")
    void aBackPressuredSendIsSentAgainUntilItGoesThrough() {
        Session session = mock(Session.class);
        Encoder encoder = mock(Encoder.class);
        when(session.trySend(any(Encoder.class)))
                .thenReturn(Publication.BACK_PRESSURED, Publication.ADMIN_ACTION, 42L);
        long before = SessionOutboundWriter.retried();

        assertThat(SessionOutboundWriter.send(session, encoder)).isEqualTo(42L);
        verify(session, times(3)).trySend(encoder);
        assertThat(SessionOutboundWriter.retried()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("a send refused for good is returned at once")
    void aSendRefusedForGoodIsReturnedAtOnce() {
        Session session = mock(Session.class);
        Encoder encoder = mock(Encoder.class);
        when(session.trySend(any(Encoder.class))).thenReturn(Publication.NOT_CONNECTED);

        assertThat(SessionOutboundWriter.send(session, encoder)).isEqualTo(Publication.NOT_CONNECTED);
        verify(session, times(1)).trySend(encoder);
    }

    /// T-0343: Artio throws from the encode when a message is larger than the session's buffer.
    /// The send is refused and logged, not thrown to the poller that made it, and not retried.
    @Test
    @DisplayName("a message too large for the session buffer is refused not thrown")
    void aMessageTooLargeForTheSessionBufferIsRefusedNotThrown() {
        Session session = mock(Session.class);
        Encoder encoder = mock(Encoder.class);
        when(encoder.messageType()).thenReturn((long) 'y');
        when(session.trySend(any(Encoder.class))).thenThrow(new IndexOutOfBoundsException("index=16384"));

        assertThat(SessionOutboundWriter.send(session, encoder)).isEqualTo(SessionOutboundWriter.MESSAGE_TOO_LARGE);
        verify(session, times(1)).trySend(encoder);
        assertThat(SessionOutboundWriter.retryable(SessionOutboundWriter.MESSAGE_TOO_LARGE)).isFalse();
    }

    @Test
    @DisplayName("only a passing refusal is retryable")
    void onlyAPassingRefusalIsRetryable() {
        assertThat(SessionOutboundWriter.retryable(Publication.BACK_PRESSURED)).isTrue();
        assertThat(SessionOutboundWriter.retryable(Publication.ADMIN_ACTION)).isTrue();
        assertThat(SessionOutboundWriter.retryable(Publication.NOT_CONNECTED)).isFalse();
        assertThat(SessionOutboundWriter.retryable(Publication.CLOSED)).isFalse();
        assertThat(SessionOutboundWriter.retryable(10L)).isFalse();
    }
}
