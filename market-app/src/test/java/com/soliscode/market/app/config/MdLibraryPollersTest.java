/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.library.FixLibrary;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0225 / T-0423 — the market-data processes' Artio library pollers: each turn polls the
/// library (and, for the FIX library, runs the after-poll work), and a fatal Aeron error the
/// guard takes stops the poller where any other is rethrown.
@Tag("unit")
final class MdLibraryPollersTest {

    private final FixLibrary library = mock(FixLibrary.class);
    private final AeronClientTerminationGuard guard = mock(AeronClientTerminationGuard.class);

    @Test
    @DisplayName("a FIX library poll turn runs the after-poll work and goes on")
    void aFixLibraryPollTurnRunsTheAfterPollWorkAndGoesOn() {
        AtomicInteger afterPoll = new AtomicInteger();
        when(library.poll(anyInt())).thenReturn(0, 3, 0);
        MdArtioLibraryConfiguration.LibraryPoller poller = new MdArtioLibraryConfiguration.LibraryPoller(library, 1,
                afterPoll::incrementAndGet);

        assertThat(poller.pollOnce()).isTrue();
        assertThat(poller.pollOnce()).isTrue();
        assertThat(new MdArtioLibraryConfiguration.LibraryPoller(library, 0).pollOnce()).as("busy-spin").isTrue();

        assertThat(afterPoll.get()).isEqualTo(2);
        verify(library, org.mockito.Mockito.times(3)).poll(10);
    }

    @Test
    @DisplayName("a FIX library poll failure the guard takes stops the poller, any other is rethrown")
    void aFixLibraryPollFailureTheGuardTakesStopsThePollerAnyOtherIsRethrown() {
        IllegalStateException fatal = new IllegalStateException("driver timeout");
        IllegalStateException other = new IllegalStateException("other");
        when(library.poll(anyInt())).thenThrow(fatal, other, other);
        when(guard.onPollFailure("md-library", fatal)).thenReturn(true);
        MdArtioLibraryConfiguration.LibraryPoller guarded =
                new MdArtioLibraryConfiguration.LibraryPoller(library, 1).guardedBy(guard, "md-library");

        assertThat(guarded.pollOnce()).isFalse();
        assertThatThrownBy(guarded::pollOnce).isSameAs(other);
        assertThatThrownBy(new MdArtioLibraryConfiguration.LibraryPoller(library, 1)::pollOnce).isSameAs(other);
    }

    @Test
    @DisplayName("the FIX library poller runs until the library closes")
    void theFixLibraryPollerRunsUntilTheLibraryCloses() {
        when(library.isClosed()).thenReturn(false, false, true);
        MdArtioLibraryConfiguration.LibraryPoller poller = new MdArtioLibraryConfiguration.LibraryPoller(library, 1);

        poller.start();
        poller.start();

        verify(library, timeout(5_000).times(2)).poll(10);
        poller.stop();
    }

    @Test
    @DisplayName("the FIX library poller stops when the guard takes a failure")
    void theFixLibraryPollerStopsWhenTheGuardTakesAFailure() {
        IllegalStateException fatal = new IllegalStateException("driver timeout");
        when(library.poll(anyInt())).thenThrow(fatal);
        when(guard.onPollFailure("md-library", fatal)).thenReturn(true);
        MdArtioLibraryConfiguration.LibraryPoller poller =
                new MdArtioLibraryConfiguration.LibraryPoller(library, 1).guardedBy(guard, "md-library");

        poller.start();

        verify(guard, timeout(5_000)).onPollFailure("md-library", fatal);
        poller.stop();
        verify(library, org.mockito.Mockito.times(1)).poll(10);
    }

    @Test
    @DisplayName("a control-plane poll turn goes on, or stops on a failure the guard takes")
    void aControlPlanePollTurnGoesOnOrStopsOnAFailureTheGuardTakes() {
        IllegalStateException fatal = new IllegalStateException("driver timeout");
        IllegalStateException other = new IllegalStateException("other");
        when(library.poll(anyInt())).thenReturn(0, 2).thenThrow(fatal, other);
        when(guard.onPollFailure("md-sbe-control-plane-library", fatal)).thenReturn(true);
        MdSbeConfiguration.ControlPlaneLibraryPoller poller =
                new MdSbeConfiguration.ControlPlaneLibraryPoller(library, guard);

        assertThat(poller.pollOnce()).isTrue();
        assertThat(poller.pollOnce()).isTrue();
        assertThat(poller.pollOnce()).isFalse();
        assertThatThrownBy(poller::pollOnce).isSameAs(other);
        verify(guard, never()).onPollFailure(eq("md-library"), any());
    }

    @Test
    @DisplayName("the control-plane poller runs until the library closes")
    void theControlPlanePollerRunsUntilTheLibraryCloses() {
        when(library.isClosed()).thenReturn(false, true);
        when(library.poll(anyInt())).thenReturn(1);
        MdSbeConfiguration.ControlPlaneLibraryPoller poller =
                new MdSbeConfiguration.ControlPlaneLibraryPoller(library, guard);

        poller.start();
        poller.start();

        verify(library, timeout(5_000)).poll(10);
        poller.stop();
        verify(library, org.mockito.Mockito.times(1)).poll(10);
    }
}
