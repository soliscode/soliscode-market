/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import io.aeron.ExclusivePublication;
import io.aeron.Publication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Unit test for {@link AeronChannelBinding}. Mockito 5.x's inline mock-maker
/// mocks the final {@link ExclusivePublication}, so no MediaDriver is needed —
/// the binding's fan-out and back-pressure bookkeeping is exercised against
/// canned `offer` return codes.
@Tag("unit")
final class AeronChannelBindingTest {

    private final UnsafeBuffer buf = new UnsafeBuffer(new byte[64]);

    @Test
    void emptyPublicationListRejected() {
        assertThatThrownBy(() -> new AeronChannelBinding(
                "live", MdSbeTransportKind.AERON_IPC, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least one publication");
    }

    @Test
    void exposesChannelNameKindAndPublicationCount() {
        final ExclusivePublication a = mock(ExclusivePublication.class);
        final ExclusivePublication b = mock(ExclusivePublication.class);
        final AeronChannelBinding binding =
                new AeronChannelBinding("live", MdSbeTransportKind.AERON_MULTICAST, a, b);
        assertThat(binding.channelName()).isEqualTo("live");
        assertThat(binding.kind()).isEqualTo(MdSbeTransportKind.AERON_MULTICAST);
        assertThat(binding.publicationCount()).isEqualTo(2);
    }

    /// T-0232: a binding says where a subscriber listens, one descriptor per publication.
    @Test
    void endpointsNameEachPublicationsChannelAndStream() {
        final ExclusivePublication a = mock(ExclusivePublication.class);
        final ExclusivePublication b = mock(ExclusivePublication.class);
        org.mockito.Mockito.when(a.channel()).thenReturn("aeron:udp?endpoint=239.10.0.1:14001");
        org.mockito.Mockito.when(a.streamId()).thenReturn(1);
        org.mockito.Mockito.when(b.channel()).thenReturn("aeron:udp?endpoint=239.10.0.2:14002");
        org.mockito.Mockito.when(b.streamId()).thenReturn(2);

        final AeronChannelBinding binding = new AeronChannelBinding("live",
                MdSbeTransportKind.AERON_MULTICAST, a, b);

        assertThat(binding.endpoints()).containsExactly(
                "aeron:udp?endpoint=239.10.0.1:14001;stream=1", "aeron:udp?endpoint=239.10.0.2:14002;stream=2");
    }

    @Test
    void theTransportKindFollowsTheChannel() {
        assertThat(AeronChannelBinding.kindOf("aeron:ipc")).isEqualTo(MdSbeTransportKind.AERON_IPC);
        assertThat(AeronChannelBinding.kindOf("aeron:ipc?term-length=64k")).isEqualTo(MdSbeTransportKind.AERON_IPC);
        assertThat(AeronChannelBinding.kindOf("aeron:udp?endpoint=239.10.0.1:14001"))
                .isEqualTo(MdSbeTransportKind.AERON_MULTICAST);
    }

    @Test
    void nextSeqNumIsMonotonic() {
        final ExclusivePublication a = mock(ExclusivePublication.class);
        final AeronChannelBinding binding =
                new AeronChannelBinding("live", MdSbeTransportKind.AERON_IPC, a);
        assertThat(binding.nextSeqNum()).isEqualTo(1L);
        assertThat(binding.nextSeqNum()).isEqualTo(2L);
        assertThat(binding.nextSeqNum()).isEqualTo(3L);
    }

    @Test
    void backPressuredPublicationDoesNotShortCircuitSibling() {
        final ExclusivePublication a = mock(ExclusivePublication.class);
        final ExclusivePublication b = mock(ExclusivePublication.class);
        when(a.offer(any(), anyInt(), anyInt())).thenReturn(Publication.BACK_PRESSURED);
        when(b.offer(any(), anyInt(), anyInt())).thenReturn(42L); // success

        final AeronChannelBinding binding =
                new AeronChannelBinding("live", MdSbeTransportKind.AERON_IPC, a, b);
        binding.publish(buf, 0, 16);

        // Both publications were offered to — A's failure did not short-circuit B.
        verify(a, atLeastOnce()).offer(any(), anyInt(), anyInt());
        verify(b, atLeastOnce()).offer(any(), anyInt(), anyInt());
        assertThat(binding.backPressureCount()).isEqualTo(1L);
        assertThat(binding.backPressureCount(0)).isEqualTo(1L);
        assertThat(binding.backPressureCount(1)).isZero();
    }

    @Test
    void closedOutcomeIncrementsClosedCount() {
        final ExclusivePublication a = mock(ExclusivePublication.class);
        when(a.offer(any(), anyInt(), anyInt())).thenReturn(Publication.CLOSED);

        final AeronChannelBinding binding =
                new AeronChannelBinding("live", MdSbeTransportKind.AERON_IPC, a);
        binding.publish(buf, 0, 16);
        assertThat(binding.closedCount()).isEqualTo(1L);
        assertThat(binding.closedCount(0)).isEqualTo(1L);
    }

    @Test
    void notConnectedAndAdminActionCountedPerPublication() {
        final ExclusivePublication a = mock(ExclusivePublication.class);
        when(a.offer(any(), anyInt(), anyInt()))
                .thenReturn(Publication.NOT_CONNECTED)
                .thenReturn(Publication.ADMIN_ACTION);

        final AeronChannelBinding binding =
                new AeronChannelBinding("live", MdSbeTransportKind.AERON_IPC, a);
        binding.publish(buf, 0, 16);
        binding.publish(buf, 0, 16);
        assertThat(binding.notConnectedCount()).isEqualTo(1L);
        assertThat(binding.adminActionCount()).isEqualTo(1L);
        assertThat(binding.notConnectedCount(0)).isEqualTo(1L);
        assertThat(binding.adminActionCount(0)).isEqualTo(1L);
    }

    @Test
    void successfulOfferRecordsNoFailures() {
        final ExclusivePublication a = mock(ExclusivePublication.class);
        when(a.offer(any(), anyInt(), anyInt())).thenReturn(100L);

        final AeronChannelBinding binding =
                new AeronChannelBinding("live", MdSbeTransportKind.AERON_IPC, a);
        binding.publish(buf, 0, 16);
        assertThat(binding.backPressureCount()).isZero();
        assertThat(binding.notConnectedCount()).isZero();
        assertThat(binding.adminActionCount()).isZero();
        assertThat(binding.closedCount()).isZero();
    }

    @Test
    void closeClosesAllPublicationsAndSwallowsExceptions() {
        final ExclusivePublication a = mock(ExclusivePublication.class);
        final ExclusivePublication b = mock(ExclusivePublication.class);
        org.mockito.Mockito.doThrow(new RuntimeException("boom")).when(a).close();

        final AeronChannelBinding binding =
                new AeronChannelBinding("live", MdSbeTransportKind.AERON_IPC, a, b);
        binding.close(); // must not propagate a's exception
        verify(a).close();
        verify(b).close();
    }
}
