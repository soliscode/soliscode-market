/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0266 / T-0423 — [MdSessionStates] against a mocked etcd: what it reads at start, follows
/// through its watch, and writes for a subscription change and at a checkpoint.
@Tag("unit")
final class MdSessionStatesRecordTest {

    private static final String PREFIX = "/market/orchestrator/market-data/r1/";
    private static final String SESSIONS = PREFIX + "sessions/";
    private static final byte[] REQUEST = "35=V".getBytes(StandardCharsets.US_ASCII);

    private final MockEtcd etcd = new MockEtcd();
    private final MdSessionStates states = new MdSessionStates(etcd.client(), PREFIX);

    @AfterEach
    void tearDown() {
        states.close();
    }

    @Test
    @DisplayName("the records read at start and put by the watch are the participants' states")
    void theRecordsReadAtStartAndPutByTheWatchAreTheParticipantsStates() {
        etcd.record(SESSIONS + "CLIENT-A", "inbound=4\noutbound=9\n");
        etcd.record(PREFIX + "slots/0", "{\"process\":1}");
        states.start(List::of);

        assertThat(states.state("CLIENT-A")).extracting(MdSessionStates.State::inbound).isEqualTo(4);
        etcd.deliver(MockEtcd.put(SESSIONS + "CLIENT-B", "inbound=2\noutbound=3\n"),
                MockEtcd.put(PREFIX + "elsewhere", "inbound=1\n"));
        assertThat(states.state("CLIENT-B")).extracting(MdSessionStates.State::outbound).isEqualTo(3);

        etcd.deliver(MockEtcd.delete(SESSIONS + "CLIENT-A"), MockEtcd.delete(PREFIX + "elsewhere"));

        assertThat(states.state("CLIENT-A")).isNull();
        assertThat(states.state("CLIENT-B")).isNotNull();
    }

    @Test
    @DisplayName("a request is recorded under the participant's sequence numbers and a cancel removes it")
    void aRequestIsRecordedUnderTheParticipantsSequenceNumbersAndACancelRemovesIt() {
        states.requested("CLIENT-A", "REQ-1", REQUEST);
        MdSessionStates.State first = stateOf("CLIENT-A");
        assertThat(first.inbound()).isZero();
        assertThat(first.requests()).containsOnlyKeys("REQ-1");

        states.restart("CLIENT-A", 6, 8);
        states.requested("CLIENT-A", "REQ-2", REQUEST);
        states.cancelled("CLIENT-A", "REQ-9");
        states.cancelled("CLIENT-Z", "REQ-1");
        MdSessionStates.State second = stateOf("CLIENT-A");
        assertThat(second.inbound()).isEqualTo(6);
        assertThat(second.outbound()).isEqualTo(8);
        assertThat(second.requests()).containsOnlyKeys("REQ-2");

        states.cancelled("CLIENT-A", "REQ-2");

        assertThat(stateOf("CLIENT-A").requests()).isEmpty();
        assertThat(MdSessionStates.decode(etcd.puts().get(SESSIONS + "CLIENT-A")).requests()).isEmpty();
        assertThat(etcd.putOrder()).hasSize(4);
    }

    @Test
    @DisplayName("a checkpoint writes only the sessions whose numbers changed and keeps their requests")
    void aCheckpointWritesOnlyTheSessionsWhoseNumbersChangedAndKeepsTheirRequests() {
        states.requested("CLIENT-A", "REQ-1", REQUEST);
        states.restart("CLIENT-B", 5, 5);
        int before = etcd.putOrder().size();

        states.checkpoint(List.of(new MdSessionStates.Live("CLIENT-A", 3, 0),
                new MdSessionStates.Live("CLIENT-B", 5, 5),
                new MdSessionStates.Live("CLIENT-C", 1, 2),
                new MdSessionStates.Live("CLIENT-B", 5, 6)));

        assertThat(etcd.putOrder().subList(before, etcd.putOrder().size()))
                .containsExactly(SESSIONS + "CLIENT-A", SESSIONS + "CLIENT-C", SESSIONS + "CLIENT-B");
        MdSessionStates.State a = MdSessionStates.decode(etcd.puts().get(SESSIONS + "CLIENT-A"));
        assertThat(a.inbound()).isEqualTo(3);
        assertThat(a.requests()).containsOnlyKeys("REQ-1");
        assertThat(states.state("CLIENT-C")).extracting(MdSessionStates.State::outbound).isEqualTo(2);
        assertThat(states.state("CLIENT-B")).extracting(MdSessionStates.State::outbound).isEqualTo(6);
    }

    @Test
    @DisplayName("after release the records are read from etcd's copy again")
    void afterReleaseTheRecordsAreReadFromEtcdsCopyAgain() {
        etcd.record(SESSIONS + "CLIENT-A", "inbound=4\noutbound=9\n");
        states.start(List::of);
        states.restart("CLIENT-A", 7, 7);
        assertThat(states.state("CLIENT-A")).extracting(MdSessionStates.State::inbound).isEqualTo(7);

        states.release();

        assertThat(stateOf("CLIENT-A").inbound()).isEqualTo(4);
        assertThat(stateOf("CLIENT-A").outbound()).isEqualTo(9);
    }

    private MdSessionStates.State stateOf(final String compId) {
        return Objects.requireNonNull(states.state(compId), compId);
    }
}
