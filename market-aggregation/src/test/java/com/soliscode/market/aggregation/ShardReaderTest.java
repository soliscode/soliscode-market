/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.cluster.ClientBlockException;
import com.soliscode.market.cluster.OutputRecordingException;

import io.aeron.archive.client.ArchiveException;
import io.aeron.exceptions.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0539 (ADR 055, sections 2 and 10): which failure of a shard's reader is the member's, so that
/// the reader moves to another follower, and which is the recordings' own, so that the replica
/// stops.
@Tag("unit")
class ShardReaderTest {

    @Test
    @DisplayName("a member that stops answering, ends a replay or no longer holds the place is moved away from")
    void theMembersFailures() {
        assertThat(ShardReader.memberGone(new OutputRecordingException(OutputRecordingException.Reason.UNAVAILABLE,
                "the member's archive ended the replay"))).isTrue();
        assertThat(ShardReader.memberGone(new OutputRecordingException(OutputRecordingException.Reason.BEHIND,
                "the recording starts later"))).isTrue();
        // The archive did not answer a request for a log replay in time, in the middle of a batch.
        assertThat(ShardReader.memberGone(new TimeoutException("awaiting response"))).isTrue();
        assertThat(ShardReader.memberGone(new ArchiveException("the archive is closing"))).isTrue();
        // A reader's own timeout of a replay.
        assertThat(ShardReader.memberGone(new IllegalStateException("recording 3 cannot be replayed"))).isTrue();
    }

    @Test
    @DisplayName("what the recordings say, or what the records cannot take, stops the replica")
    void theRecordingsOwnErrors() {
        for (final OutputRecordingException.Reason reason : new OutputRecordingException.Reason[] {
            OutputRecordingException.Reason.AHEAD_OF_FORK, OutputRecordingException.Reason.NOT_OF_THIS_LOG,
            OutputRecordingException.Reason.DISAGREES, OutputRecordingException.Reason.BROKEN}) {
            assertThat(ShardReader.memberGone(new OutputRecordingException(reason, "refused"))).as("%s", reason)
                    .isFalse();
        }
        assertThat(ShardReader.memberGone(new ClientBlockException(ClientBlockException.Reason.NO_BLOCK,
                "a new order's entry with no client block"))).isFalse();
        assertThat(ShardReader.memberGone(new AggregationException(AggregationException.Reason.AMBIGUOUS_ORDER,
                "two open records"))).isFalse();
        assertThat(ShardReader.memberGone(new NullPointerException("a fault of the code"))).isFalse();
    }
}
