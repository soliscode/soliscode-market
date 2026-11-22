/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.cluster.ShardMigrationAgent;
import com.soliscode.market.cluster.ShardedClusterTransport;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.kv.PutResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// ADR 041 (T-0092) — the session process follows the coordinator's migration records
/// ([MigrationFollower]): a move is begun once per start time, cut over once caught up, abandoned
/// when aborted; a move that cannot begin is recorded as failed in its progress record.
@Tag("unit")
class MigrationFollowerTest {

    private static final int INSTRUMENT = 7;
    private static final long STARTED = 1_000L;

    private final Client client = mock(Client.class);
    private final KV kv = mock(KV.class);
    private final ShardedClusterTransport venue = mock(ShardedClusterTransport.class);
    private final ShardMigrationAgent agent = mock(ShardMigrationAgent.class);
    private MigrationFollower follower;

    @BeforeEach
    void setUp() {
        when(client.getKVClient()).thenReturn(kv);
        when(kv.put(any(ByteSequence.class), any(ByteSequence.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(PutResponse.class)));
        when(venue.shardOf(INSTRUMENT)).thenReturn(0);
        follower = new MigrationFollower(client, "/market/migrations", venue, agent);
    }

    @Test
    @DisplayName("a move is begun once per start time, through every phase up to SYNC")
    void aMoveIsBegunOncePerStartTime() {
        follower.follow(INSTRUMENT, 0, 1, "SUBSCRIBE", STARTED);
        follower.follow(INSTRUMENT, 0, 1, "CATCH_UP", STARTED);
        follower.follow(INSTRUMENT, 0, 1, "SYNC", STARTED);
        verify(agent, times(1)).begin(INSTRUMENT, 1);

        follower.follow(INSTRUMENT, 0, 1, "INITIAL_SNAPSHOT", STARTED + 1);
        verify(agent, times(2)).begin(INSTRUMENT, 1);
    }

    @Test
    @DisplayName("a move is cut over only when it is this move and catching up")
    void aMoveIsCutOverWhenCaughtUp() {
        follower.follow(INSTRUMENT, 0, 1, "CUT_OVER", STARTED);
        verify(agent, never()).cutOver(anyInt());

        follower.follow(INSTRUMENT, 0, 1, "SUBSCRIBE", STARTED);
        when(agent.progress(INSTRUMENT)).thenReturn(Optional.empty());
        follower.follow(INSTRUMENT, 0, 1, "CUT_OVER", STARTED);
        when(agent.progress(INSTRUMENT)).thenReturn(Optional.of(progress(ShardMigrationAgent.State.COPYING)));
        follower.follow(INSTRUMENT, 0, 1, "CUT_OVER", STARTED);
        verify(agent, never()).cutOver(anyInt());

        when(agent.progress(INSTRUMENT)).thenReturn(Optional.of(progress(ShardMigrationAgent.State.CATCHING_UP)));
        follower.follow(INSTRUMENT, 0, 1, "CUT_OVER", STARTED);
        verify(agent).cutOver(INSTRUMENT);
    }

    @Test
    @DisplayName("an aborted move is abandoned if it is this one; a finished or unknown phase does nothing")
    void anAbortedMoveIsAbandoned() {
        follower.follow(INSTRUMENT, 0, 1, "ABORTED", STARTED);
        verify(agent, never()).cancel(anyInt());
        follower.follow(INSTRUMENT, 0, 1, "SUBSCRIBE", STARTED);
        follower.follow(INSTRUMENT, 0, 1, "DONE", STARTED);
        follower.follow(INSTRUMENT, 0, 1, "ABORTED", STARTED);
        verify(agent).cancel(INSTRUMENT);
    }

    @Test
    @DisplayName("a move from a shard the instrument is not on fails, and its progress says so once")
    void aMoveFromTheWrongShardFails() {
        follower.follow(INSTRUMENT, 2, 1, "SUBSCRIBE", STARTED);
        follower.follow(INSTRUMENT, 2, 1, "SUBSCRIBE", STARTED + 1);

        verify(agent, never()).begin(anyInt(), anyInt());
        ArgumentCaptor<ByteSequence> key = ArgumentCaptor.forClass(ByteSequence.class);
        ArgumentCaptor<ByteSequence> value = ArgumentCaptor.forClass(ByteSequence.class);
        verify(kv, times(1)).put(key.capture(), value.capture());
        assertThat(key.getValue().toString(StandardCharsets.UTF_8)).isEqualTo("/market/migrations-progress/7");
        assertThat(value.getValue().toString(StandardCharsets.UTF_8))
                .contains("\"state\":\"FAILED\"", "is on shard 0, not on shard 2", "\"updatedAtEpochMillis\":");
    }

    @Test
    @DisplayName("a move the agent refuses fails, with the agent's reason")
    void aMoveTheAgentRefusesFails() {
        doThrow(new IllegalStateException("already moving")).when(agent).begin(INSTRUMENT, 1);
        follower.follow(INSTRUMENT, 0, 1, "SUBSCRIBE", STARTED);

        ArgumentCaptor<ByteSequence> value = ArgumentCaptor.forClass(ByteSequence.class);
        verify(kv).put(any(ByteSequence.class), value.capture());
        assertThat(value.getValue().toString(StandardCharsets.UTF_8)).contains("already moving");
    }

    @Test
    @DisplayName("each followed move's progress is written when it changes")
    void progressIsWrittenWhenItChanges() {
        follower.follow(INSTRUMENT, 0, 1, "SUBSCRIBE", STARTED);
        when(agent.progress(INSTRUMENT)).thenReturn(Optional.of(progress(ShardMigrationAgent.State.CATCHING_UP)));
        follower.writeProgress();
        follower.writeProgress();
        verify(kv, times(1)).put(any(ByteSequence.class), any(ByteSequence.class));
        follower.close();
    }

    private static ShardMigrationAgent.Progress progress(final ShardMigrationAgent.State state) {
        return new ShardMigrationAgent.Progress(INSTRUMENT, 0, 1, state, 5L, 9L, 8L, -1L, null);
    }
}
