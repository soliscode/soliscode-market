/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.concurrent.TimeUnit;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.aeron.Publication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0269 (ADR 043) — the active's journal never waits for its spare: a record is offered,
/// back pressure is waited out briefly, and a record that cannot be offered is dropped (and the
/// first drop, and every thousandth, logged).
@Tag("unit")
class SessionJournalPublisherOfferTest {

    private static final long PATIENCE = TimeUnit.MILLISECONDS.toNanos(2);

    private final Publication publication = mock(Publication.class);
    private final UnsafeBuffer record = new UnsafeBuffer(new byte[64]);

    @Test
    @DisplayName("a record offered at once, or after back pressure clears, is offered")
    void aRecordIsOfferedAtOnceOrAfterBackPressure() {
        when(publication.offer(any(DirectBuffer.class), eq(0), eq(20))).thenReturn(Publication.BACK_PRESSURED,
                Publication.ADMIN_ACTION, 128L);
        assertThat(SessionJournalPublisher.offer(publication, record, 20, TimeUnit.SECONDS.toNanos(5))).isTrue();
        verify(publication, times(3)).offer(any(DirectBuffer.class), eq(0), eq(20));
    }

    @Test
    @DisplayName("a closed or full stream drops the record at once")
    void aClosedOrFullStreamDropsAtOnce() {
        when(publication.offer(any(DirectBuffer.class), anyInt(), anyInt())).thenReturn(Publication.CLOSED);
        assertThat(SessionJournalPublisher.offer(publication, record, 20, PATIENCE)).isFalse();
        when(publication.offer(any(DirectBuffer.class), anyInt(), anyInt()))
                .thenReturn(Publication.MAX_POSITION_EXCEEDED);
        assertThat(SessionJournalPublisher.offer(publication, record, 20, PATIENCE)).isFalse();
        verify(publication, times(2)).offer(any(DirectBuffer.class), anyInt(), anyInt());
    }

    @Test
    @DisplayName("back pressure that lasts past the patience drops the record")
    void lastingBackPressureDropsTheRecord() {
        when(publication.offer(any(DirectBuffer.class), anyInt(), anyInt())).thenReturn(Publication.NOT_CONNECTED);
        assertThat(SessionJournalPublisher.offer(publication, record, 20, PATIENCE)).isFalse();
        verify(publication, atLeast(2)).offer(any(DirectBuffer.class), anyInt(), anyInt());
    }

    @Test
    @DisplayName("the first drop and every thousandth are logged")
    void theFirstDropAndEveryThousandthAreLogged() {
        assertThat(SessionJournalPublisher.warnsOfDrop(1L)).isTrue();
        assertThat(SessionJournalPublisher.warnsOfDrop(2L)).isFalse();
        assertThat(SessionJournalPublisher.warnsOfDrop(999L)).isFalse();
        assertThat(SessionJournalPublisher.warnsOfDrop(1000L)).isTrue();
        assertThat(SessionJournalPublisher.warnsOfDrop(3000L)).isTrue();
    }
}
