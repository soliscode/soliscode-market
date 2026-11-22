/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.marketdata.ClusterFeedSequence;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import io.aeron.ExclusivePublication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/// Unit tests for [ClusterLineChannelBinding]: which line it publishes on, one publication per
/// shard, the switch from one line to the other, and what it drops.
@Tag("unit")
final class ClusterLineChannelBindingTest {

    private static final int SHARDS = 2;

    private final ClusterFeedSequence sequence = new ClusterFeedSequence();
    private final List<Opened> opened = new ArrayList<>();
    private final AtomicInteger resourcesClosed = new AtomicInteger();
    private final ClusterLineChannelBinding binding = new ClusterLineChannelBinding("live",
            MdSbeTransportKind.AERON_MULTICAST, sequence, SHARDS, this::open,
            List.of("udp://a", "udp://b"), resourcesClosed::incrementAndGet);
    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[16]);

    @Test
    void withNoLineEveryMessageIsDropped() {
        sequence.set(0, 1L);
        binding.publish(buffer, 0, 8);

        assertThat(binding.line()).isNull();
        assertThat(binding.dropped()).isEqualTo(1L);
        assertThat(opened).isEmpty();
    }

    @Test
    void aLineOpensOnePublicationPerShardAndPublishesOnTheShardOfTheMessage() {
        binding.line(ClusterLineChannelBinding.Line.A);
        sequence.set(1, 42L);

        binding.publish(buffer, 0, 8);

        assertThat(binding.line()).isEqualTo(ClusterLineChannelBinding.Line.A);
        assertThat(opened).extracting(o -> o.shard + ":" + o.line).containsExactly("0:A", "1:A");
        verify(opened.get(1).publication).offer(buffer, 0, 8);
        verify(opened.get(0).publication, never()).offer(buffer, 0, 8);
        assertThat(binding.nextSeqNum()).isEqualTo(42L);
        assertThat(binding.dropped()).isZero();
    }

    @Test
    void aShardBeyondThoseOpenedIsDropped() {
        binding.line(ClusterLineChannelBinding.Line.A);
        sequence.set(SHARDS, 1L);

        binding.publish(buffer, 0, 8);

        assertThat(binding.dropped()).isEqualTo(1L);
    }

    @Test
    void settingTheSameLineAgainOpensNothing() {
        binding.line(ClusterLineChannelBinding.Line.A);
        binding.line(ClusterLineChannelBinding.Line.A);

        assertThat(opened).hasSize(SHARDS);
    }

    @Test
    void switchingLinesOpensTheNewOneThenClosesTheOld() {
        binding.line(ClusterLineChannelBinding.Line.A);
        binding.line(ClusterLineChannelBinding.Line.B);

        assertThat(opened).extracting(o -> o.shard + ":" + o.line).containsExactly("0:A", "1:A", "0:B", "1:B");
        verify(opened.get(0).publication).close();
        verify(opened.get(1).publication).close();
        verify(opened.get(2).publication, never()).close();
        assertThat(binding.line()).isEqualTo(ClusterLineChannelBinding.Line.B);
    }

    @Test
    void closeStopsPublishingAndReleasesTheResources() {
        binding.line(ClusterLineChannelBinding.Line.B);

        binding.close();

        assertThat(binding.line()).isNull();
        verify(opened.get(0).publication).close();
        verify(opened.get(1).publication).close();
        assertThat(resourcesClosed.get()).isEqualTo(1);
        sequence.set(0, 1L);
        binding.publish(buffer, 0, 8);
        assertThat(binding.dropped()).isEqualTo(1L);
    }

    @Test
    void describesItsChannel() {
        assertThat(binding.channelName()).isEqualTo("live");
        assertThat(binding.kind()).isEqualTo(MdSbeTransportKind.AERON_MULTICAST);
        final List<String> endpoints = binding.endpoints();
        endpoints.clear();
        assertThat(binding.endpoints()).as("a copy").containsExactly("udp://a", "udp://b");
    }

    private ExclusivePublication open(final int shard, final ClusterLineChannelBinding.Line line) {
        final ExclusivePublication publication = mock(ExclusivePublication.class);
        opened.add(new Opened(shard, line, publication));
        return publication;
    }

    private record Opened(int shard, ClusterLineChannelBinding.Line line, ExclusivePublication publication) {
    }
}
