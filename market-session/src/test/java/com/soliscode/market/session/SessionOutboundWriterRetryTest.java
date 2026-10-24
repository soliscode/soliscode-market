package com.soliscode.market.session;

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
    void aBackPressuredSend_isSentAgain_untilItGoesThrough() {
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
    void aSendRefusedForGood_isReturnedAtOnce() {
        Session session = mock(Session.class);
        Encoder encoder = mock(Encoder.class);
        when(session.trySend(any(Encoder.class))).thenReturn(Publication.NOT_CONNECTED);

        assertThat(SessionOutboundWriter.send(session, encoder)).isEqualTo(Publication.NOT_CONNECTED);
        verify(session, times(1)).trySend(encoder);
    }

    @Test
    void onlyAPassingRefusal_isRetryable() {
        assertThat(SessionOutboundWriter.retryable(Publication.BACK_PRESSURED)).isTrue();
        assertThat(SessionOutboundWriter.retryable(Publication.ADMIN_ACTION)).isTrue();
        assertThat(SessionOutboundWriter.retryable(Publication.NOT_CONNECTED)).isFalse();
        assertThat(SessionOutboundWriter.retryable(Publication.CLOSED)).isFalse();
        assertThat(SessionOutboundWriter.retryable(10L)).isFalse();
    }
}
