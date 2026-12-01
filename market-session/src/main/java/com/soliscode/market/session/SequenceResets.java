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
import java.util.Comparator;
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
    private final Set<Awaited> awaiting = new TreeSet<>(Comparator.comparing(Awaited::compId)
            .thenComparing(Awaited::version));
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
                        awaiting.add(Awaited.parse(line));
                    }
                }
            } catch (final IOException e) {
                throw new UncheckedIOException("cannot read the sequence resets in " + fileArg, e);
            }
        }
    }

    /// Whether the numbers of `compId`'s session in `version` were reset while it was logged off, and
    /// it has not logged on in that version since.
    ///
    /// @param compId the participant's CompID
    /// @param version the session's version (`BeginString`)
    /// @return whether its next Logon at 1 in that version continues the session
    public synchronized boolean awaitingFirstLogon(final String compId, final String version) {
        return awaiting.contains(new Awaited(compId, version));
    }

    /// The participant has logged on in a version. Its sessions in other versions are still awaited.
    ///
    /// @param compId its CompID
    /// @param version the session's version (`BeginString`)
    public synchronized void loggedOn(final String compId, final String version) {
        if (awaiting.remove(new Awaited(compId, version))) {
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
    /// @param offline the sessions whose numbers were reset while they were logged off
    /// @return whether the reset is new (a second marker of the date, or one sent again, is not)
    public synchronized boolean reset(final LocalDate date, final Collection<Awaited> offline) {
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
        awaiting.forEach(entry -> lines.add(entry.line()));
        try {
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot write the sequence resets to " + f, e);
        }
    }

    /// A session awaiting its first Logon since its numbers were reset (T-0182: a participant has one
    /// for each version). It is a line of the file, `<version> <CompID>`: a version has no space.
    ///
    /// @param compId the participant's CompID
    /// @param version the session's version (`BeginString`)
    public record Awaited(String compId, String version) {

        private String line() {
            return version + " " + compId;
        }

        private static Awaited parse(final String line) throws IOException {
            int space = line.indexOf(' ');
            if (space <= 0 || space == line.length() - 1) {
                throw new IOException("not a version and a CompID: '" + line + "'");
            }
            return new Awaited(line.substring(space + 1), line.substring(0, space));
        }
    }
}
