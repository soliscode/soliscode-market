/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.SessionOutboundWriter;

import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.Session;

/// The steps the Artio test clients share: configuring their `FixLibrary`, polling it, and
/// waiting for it, for a reply and for a disconnect.
public final class ArtioLibraries {

    private static final int POLL_FRAGMENT_LIMIT = 10;
    private static final long PARK_NANOS = 1_000_000L;

    private ArtioLibraries() {
    }

    /// A client library's configuration: IPC to the engine, the client's monitoring file, every
    /// session acquired handled by `handler`.
    ///
    /// @param handler the client
    /// @param monitoring the library's monitoring file
    /// @param aeronDirectory the media driver's directory, or `null` for the default
    /// @param inboundStream the library's inbound stream id, or -1 for the default
    /// @param outboundStream its outbound stream id, or -1 for the default
    /// @return the configuration
    public static LibraryConfiguration configuration(final SessionHandler handler, final Path monitoring,
            final @Nullable String aeronDirectory, final int inboundStream, final int outboundStream) {
        LibraryConfiguration cfg = new LibraryConfiguration();
        cfg.libraryAeronChannels(List.of("aeron:ipc"));
        cfg.monitoringFile(monitoring.toString());
        cfg.sessionAcquireHandler((acquiredSession, info) -> handler);
        if (aeronDirectory != null) {
            cfg.aeronContext().aeronDirectoryName(aeronDirectory);
        }
        if (inboundStream != -1) {
            cfg.inboundLibraryStream(inboundStream);
        }
        if (outboundStream != -1) {
            cfg.outboundLibraryStream(outboundStream);
        }
        return cfg;
    }

    /// Starts a daemon thread polling `library` (through [SessionOutboundWriter#poll], under the
    /// library's send lock) while `running` holds and the library is open.
    ///
    /// @param library the library
    /// @param running whether to go on
    /// @param name the thread's name
    /// @return the thread, started
    public static Thread startPolling(final FixLibrary library, final BooleanSupplier running, final String name) {
        Thread t = new Thread(() -> poll(library, running), name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    /// Polls `library` while `running` holds and the library is open, parking a millisecond when
    /// there is no work.
    ///
    /// @param library the library
    /// @param running whether to go on
    static void poll(final FixLibrary library, final BooleanSupplier running) {
        while (running.getAsBoolean() && !library.isClosed()) {
            if (SessionOutboundWriter.poll(library, POLL_FRAGMENT_LIMIT) == 0) {
                LockSupport.parkNanos(PARK_NANOS);
            }
        }
    }

    /// Waits for `library` to connect to its engine (the poll thread drives the handshake).
    ///
    /// @param library the library
    /// @param timeout how long to wait
    /// @param what the library, for the failure message
    /// @throws IllegalStateException if it does not connect in time
    public static void awaitConnected(final FixLibrary library, final Duration timeout, final String what) {
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        while (!library.isConnected() && System.nanoTime() < deadlineNs) {
            LockSupport.parkNanos(PARK_NANOS);
        }
        if (!library.isConnected()) {
            throw new IllegalStateException(what + " did not connect to the engine within " + timeout);
        }
    }

    /// Waits for an Artio reply to complete.
    ///
    /// @param reply the reply
    /// @param timeout how long to wait
    /// @param what the reply, for the failure message
    /// @throws IllegalStateException if it is still executing after `timeout`, or ended in error
    public static void awaitReply(final Reply<?> reply, final Duration timeout, final String what) {
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        while (reply.isExecuting() && System.nanoTime() < deadlineNs) {
            LockSupport.parkNanos(PARK_NANOS);
        }
        if (!reply.hasCompleted()) {
            throw new IllegalStateException(what + " did not complete within " + timeout + "; state="
                    + reply.state() + (reply.hasErrored() ? " error=" + reply.error() : ""));
        }
    }

    /// Waits, at most `timeout` and without failing, for `session` to be disconnected, while
    /// `running` holds (the poll thread must run for the disconnect to be seen).
    ///
    /// @param session the session
    /// @param timeout how long to wait
    /// @param running whether the poll thread runs
    public static void awaitDisconnected(final Session session, final Duration timeout,
            final BooleanSupplier running) {
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        while (running.getAsBoolean() && session.state() != SessionState.DISCONNECTED
                && System.nanoTime() < deadlineNs) {
            LockSupport.parkNanos(PARK_NANOS);
        }
    }
}
