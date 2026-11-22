/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.jspecify.annotations.Nullable;

/// T-0237 — the order-entry sessions' daily sequence reset, as the session layer keeps it: the last
/// business date whose end reset the numbers, and the participants whose numbers were reset while
/// they were logged off and who have not logged on since.
///
/// Such a participant's first Logon of the new day starts at `MsgSeqNum=1` and continues the
/// session: the reports made for it since the reset are numbered from 1 too, and it asks for them.
/// Any other Logon at 1 starts the session afresh ([OrderEntryAuthenticationStrategy#startsAfresh]).
///
/// With a file (`market.persistence.session-path`) the state is kept across restarts, as the
/// sessions' numbers are; without one, for the process's life.
///
/// Thread safety: synchronized; the Logon's check runs on the engine's thread, the rest on the
/// session layer's.
public final class SequenceResets {

    private static final String DATE = "reset-date=";

    private final @Nullable Path file;
    private final Set<String> awaiting = new TreeSet<>();
    private @Nullable LocalDate lastReset;

    /// The state for the process's life only.
    public SequenceResets() {
        this(null);
    }

    /// The state kept in `fileArg`, read from it if it exists.
    ///
    /// @param fileArg the file, or `null` for none
    public SequenceResets(final @Nullable Path fileArg) {
        this.file = fileArg;
        if (fileArg != null && Files.exists(fileArg)) {
            try {
                for (final String line : Files.readAllLines(fileArg, StandardCharsets.UTF_8)) {
                    if (line.startsWith(DATE)) {
                        lastReset = LocalDate.parse(line.substring(DATE.length()));
                    } else if (!line.isBlank()) {
                        awaiting.add(line.trim());
                    }
                }
            } catch (final IOException e) {
                throw new UncheckedIOException("cannot read the sequence resets in " + fileArg, e);
            }
        }
    }

    /// Whether `compId`'s numbers were reset while it was logged off, and it has not logged on since.
    ///
    /// @param compId the participant's CompID
    /// @return whether its next Logon at 1 continues the session
    public synchronized boolean awaitingFirstLogon(final String compId) {
        return awaiting.contains(compId);
    }

    /// The participant has logged on.
    ///
    /// @param compId its CompID
    public synchronized void loggedOn(final String compId) {
        if (awaiting.remove(compId)) {
            save();
        }
    }

    /// The last business date whose end reset the numbers.
    ///
    /// @return the date, or `null` if none has
    public synchronized @Nullable LocalDate lastReset() {
        return lastReset;
    }

    /// Records the reset at the end of `date`, unless it is recorded already.
    ///
    /// @param date the business date that ended
    /// @param offline the participants whose numbers were reset while they were logged off
    /// @return whether the reset is new (a second marker of the date, or one sent again, is not)
    public synchronized boolean reset(final LocalDate date, final Collection<String> offline) {
        if (lastReset != null && !date.isAfter(lastReset)) {
            return false;
        }
        lastReset = date;
        awaiting.addAll(offline);
        save();
        return true;
    }

    /// Whether the reset at the end of `date` is recorded already.
    ///
    /// @param date the business date
    /// @return whether it is
    public synchronized boolean isReset(final LocalDate date) {
        return lastReset != null && !date.isAfter(lastReset);
    }

    private void save() {
        Path f = file;
        if (f == null) {
            return;
        }
        List<String> lines = new ArrayList<>();
        if (lastReset != null) {
            lines.add(DATE + lastReset);
        }
        lines.addAll(awaiting);
        try {
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot write the sequence resets to " + f, e);
        }
    }
}
