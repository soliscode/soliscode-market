/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// The library steps of the Artio test clients, on mocks of Artio's library, reply and session.
@Tag("unit")
class ArtioLibrariesTest {

    private static final Duration SHORT = Duration.ofMillis(30);

    @Test
    void theConfigurationUsesIpcTheMonitoringFileAndTheStreamsGiven() {
        LibraryConfiguration cfg = ArtioLibraries.configuration(mock(SessionHandler.class), Path.of("/tmp/x/mon"),
                "/tmp/aeron-dir", 13, 14);

        assertThat(cfg.libraryAeronChannels()).containsExactly("aeron:ipc");
        assertThat(cfg.monitoringFile()).isEqualTo("/tmp/x/mon");
        assertThat(cfg.aeronContext().aeronDirectoryName()).isEqualTo("/tmp/aeron-dir");
        assertThat(cfg.inboundLibraryStream()).isEqualTo(13);
        assertThat(cfg.outboundLibraryStream()).isEqualTo(14);
    }

    @Test
    void theDefaultsAreKeptWhereNothingIsGiven() {
        LibraryConfiguration defaults = new LibraryConfiguration();
        LibraryConfiguration cfg = ArtioLibraries.configuration(mock(SessionHandler.class), Path.of("/tmp/x/mon"),
                null, -1, -1);

        assertThat(cfg.inboundLibraryStream()).isEqualTo(defaults.inboundLibraryStream());
        assertThat(cfg.outboundLibraryStream()).isEqualTo(defaults.outboundLibraryStream());
        assertThat(cfg.aeronContext().aeronDirectoryName())
                .isEqualTo(defaults.aeronContext().aeronDirectoryName());
    }

    @Test
    void awaitConnectedReturnsOnceTheLibraryConnectsAndFailsOtherwise() {
        FixLibrary library = mock(FixLibrary.class);
        when(library.isConnected()).thenReturn(false, false, true);
        ArtioLibraries.awaitConnected(library, Duration.ofSeconds(5), "FixLibrary");

        assertThatThrownBy(() -> ArtioLibraries.awaitConnected(mock(FixLibrary.class), SHORT, "MD FixLibrary"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("MD FixLibrary did not connect to the engine within");
    }

    @Test
    @SuppressWarnings("unchecked")
    void awaitReplyReturnsOnCompletionAndReportsTheStateOrErrorOtherwise() {
        Reply<Session> done = mock(Reply.class);
        when(done.isExecuting()).thenReturn(true, false);
        when(done.hasCompleted()).thenReturn(true);
        ArtioLibraries.awaitReply(done, Duration.ofSeconds(5), "Artio Reply");

        Reply<Session> executing = mock(Reply.class);
        when(executing.isExecuting()).thenReturn(true);
        when(executing.state()).thenReturn(Reply.State.EXECUTING);
        assertThatThrownBy(() -> ArtioLibraries.awaitReply(executing, SHORT, "Artio Reply"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("state=EXECUTING")
                .hasMessageNotContaining("error=");

        Reply<Session> failed = mock(Reply.class);
        when(failed.state()).thenReturn(Reply.State.ERRORED);
        when(failed.hasErrored()).thenReturn(true);
        when(failed.error()).thenReturn(new IllegalArgumentException("refused"));
        assertThatThrownBy(() -> ArtioLibraries.awaitReply(failed, SHORT, "Artio MD Reply"))
                .isInstanceOf(IllegalStateException.class).hasMessageStartingWith("Artio MD Reply did not complete")
                .hasMessageContaining("error=java.lang.IllegalArgumentException: refused");
    }

    @Test
    void awaitDisconnectedStopsAtTheDisconnectTheTimeoutOrWhenPollingStops() {
        Session session = mock(Session.class);
        when(session.state()).thenReturn(SessionState.ACTIVE, SessionState.DISCONNECTED);
        ArtioLibraries.awaitDisconnected(session, Duration.ofSeconds(5), () -> true);
        verify(session, atLeast(2)).state();

        Session active = mock(Session.class);
        when(active.state()).thenReturn(SessionState.ACTIVE);
        long start = System.nanoTime();
        ArtioLibraries.awaitDisconnected(active, SHORT, () -> true);
        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(SHORT.toNanos());

        Session unpolled = mock(Session.class);
        ArtioLibraries.awaitDisconnected(unpolled, Duration.ofSeconds(5), () -> false);
        verify(unpolled, never()).state();
    }

    @Test
    void pollPollsWhileRunningAndTheLibraryIsOpen() throws InterruptedException {
        FixLibrary library = mock(FixLibrary.class);
        when(library.poll(10)).thenReturn(0, 1, 0);
        AtomicInteger rounds = new AtomicInteger();

        ArtioLibraries.poll(library, () -> rounds.incrementAndGet() <= 3);
        verify(library, org.mockito.Mockito.times(3)).poll(10);

        FixLibrary closed = mock(FixLibrary.class);
        when(closed.isClosed()).thenReturn(true);
        Thread t = ArtioLibraries.startPolling(closed, () -> true, "poll-test");
        t.join(5_000);
        assertThat(t.isAlive()).isFalse();
        assertThat(t.isDaemon()).isTrue();
        verify(closed, never()).poll(10);
    }
}
