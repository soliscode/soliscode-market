/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.LeaseManager;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SequencerAdminCommandHandlerTest {

    private StubLeaseManager lease;
    private SequencerAdminCommandHandler handler;

    private static final class StubLeaseManager implements LeaseManager {
        boolean held = true;
        @Override public long tryAcquire()       { return 1L; }
        @Override public void heartbeat(final long t)  {}
        @Override public void release(final long t)    {}
        @Override public boolean isHeld()        { return held; }
        @Override public long currentFencingToken() { return 1L; }
    }

    private static AdminCommand command(final int type, final long correlationId) {
        return new AdminCommand() {
            @Override public int commandType()    { return type; }
            @Override public int sessionId()      { return 0; }
            @Override public int instrumentId()   { return -1; }
            @Override public int firmId()         { return 0; }
            @Override public int accountId()      { return 0; }
            @Override public long parameter()     { return 0L; }
            @Override public long correlationId() { return correlationId; }
        };
    }

    @BeforeEach
    void setUp() {
        lease = new StubLeaseManager();
        handler = new SequencerAdminCommandHandler(lease);
    }

    @Test
    @DisplayName("state mutating command when lease held returns ok with seq no")
    void stateMutatingCommandWhenLeaseHeldReturnsOkWithSeqNo() {
        List<AdminResponse> responses = new ArrayList<>();
        // commandType=1 (HALT_INSTRUMENT) is state-mutating (range 1..13)
        handler.onSequenced(100L, command(1, 42L), responses::add);

        assertThat(responses).hasSize(1);
        AdminResponse r = responses.get(0);
        assertThat(r.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(r.correlationId()).isEqualTo(42L);
        assertThat(r.sequenceNumber()).isEqualTo(100L);
        assertThat(r.payload()).isEqualTo("");
    }

    @Test
    @DisplayName("state mutating command when lease not held returns not leader")
    void stateMutatingCommandWhenLeaseNotHeldReturnsNotLeader() {
        lease.held = false;
        List<AdminResponse> responses = new ArrayList<>();
        handler.onSequenced(50L, command(5, 99L), responses::add);

        assertThat(responses).hasSize(1);
        AdminResponse r = responses.get(0);
        assertThat(r.status()).isEqualTo(AdminResponseStatus.NOT_LEADER.wireValue());
        assertThat(r.correlationId()).isEqualTo(99L);
        assertThat(r.sequenceNumber()).isEqualTo(0L);
        assertThat(r.payload()).isNotBlank();
    }

    @Test
    @DisplayName("read only command returns ok regardless of lease state")
    void readOnlyCommandReturnsOkRegardlessOfLeaseState() {
        lease.held = false;
        List<AdminResponse> responses = new ArrayList<>();
        // commandType=20 (QUERY_INSTRUMENT_STATE) is outside 1..13 range → not state-mutating
        handler.onSequenced(200L, command(20, 77L), responses::add);

        assertThat(responses).hasSize(1);
        assertThat(responses.get(0).status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(responses.get(0).sequenceNumber()).isEqualTo(200L);
    }

    @Test
    @DisplayName("command type at boundary 13 is state mutating")
    void commandTypeAtBoundary13IsStateMutating() {
        lease.held = false;
        List<AdminResponse> responses = new ArrayList<>();
        handler.onSequenced(1L, command(13, 1L), responses::add);
        assertThat(responses.get(0).status()).isEqualTo(AdminResponseStatus.NOT_LEADER.wireValue());
    }

    @Test
    @DisplayName("command type at boundary 14 is not state mutating")
    void commandTypeAtBoundary14IsNotStateMutating() {
        lease.held = false;
        List<AdminResponse> responses = new ArrayList<>();
        handler.onSequenced(1L, command(14, 1L), responses::add);
        assertThat(responses.get(0).status()).isEqualTo(AdminResponseStatus.OK.wireValue());
    }

    @Test
    @DisplayName("null response callback is ignored without exception")
    void nullResponseCallbackIsIgnoredWithoutException() {
        // Must not throw
        handler.onSequenced(1L, command(1, 1L), null);
    }
}
