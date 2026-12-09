/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import org.agrona.IoUtil;

/// T-0511 — the format marker of a member's directory: a small file that says which release's
/// formats the cluster log, its snapshots and the archive under it are written in.
///
/// The marker is in the member's base directory, beside the `cluster` and `archive` directories
/// that Aeron writes. A member writes it when those two are empty or absent, before the cluster's
/// own processes start. A member that finds contents in them and no marker, or the marker of
/// another format, does not start: the directories are of another release, and the log would be
/// misread. That is how a log written before T-0511 is refused, before one entry of it is replayed,
/// and how T-0533 refuses the directories of T-0511, whose output was never recorded.
///
/// A fresh start deletes the old marker and the two directories first, and only then writes the
/// marker: a marker of this release is never over another release's data, even if the start is cut
/// off between the two steps.
///
/// Thread safety: static methods, called once at a member's start.
final class ClusterDirectoryFormat {

    /// The marker's file name, in the member's base directory.
    static final String MARKER = "market-cluster-format";

    /// The format of a member's directories. It has a version of its own, apart from the protocol's
    /// ([ClusterProtocol#FORMAT_VERSION]): 1 was T-0511's, whose members recorded no output; 2 is
    /// T-0533's, with the output recording in the archive and version 5 of the service's snapshot;
    /// 3 is T-0520's, with the client block in the entry; 4 is T-0539's, whose engine reports each
    /// order of a cancel of all once, so a log of format 3 replays to other output than it recorded;
    /// 5 is T-0543's, whose log has the epochs that the shard gives, a longer entry header and new
    /// kinds of entry and record, with version 6 of the service's snapshot; 6 is T-0522's, with
    /// 32-bit sessions in commands, output events and snapshots (version 7; ADR 057); 7 is T-0524's,
    /// whose members write each reference price to the output (ADR 063), so a log of format 6 replays to
    /// other output than it recorded; 8 is T-0606's, whose fills carry their order's ClOrdID, ExecInst flags,
    /// firm and time, with version 10 of the service's snapshot (ADR 064), so a log of format 7 replays to
    /// other output than it recorded; 9 is T-0617's, whose RFQ records carry a trade's notional basis and a day
    /// cut's venue command id, with a new record kind (`VENUE_COMMAND_TAKEN`) and version 2 of the RFQ engine's
    /// snapshot (ADR 067, section 7), so every member, RFQ's and matching's, refuses directories of format 8.
    static final int DIRECTORY_FORMAT = 9;

    private static final String CONTENT = "market-cluster-format=" + DIRECTORY_FORMAT + "\n";

    private ClusterDirectoryFormat() {
    }

    /// Checks a member's directories before the member starts, and marks them if they are new.
    ///
    /// @param baseDir the member's base directory (it holds the `cluster` and `archive` directories)
    /// @param fresh whether the member starts with nothing: the old marker and those two directories
    ///        are deleted here, and only then is the marker written
    /// @throws IllegalStateException if the directories have contents of another release
    static void check(final File baseDir, final boolean fresh) {
        Path base = baseDir.toPath();
        Path marker = base.resolve(MARKER);
        try {
            if (fresh) {
                // The old log and archive go first: were the marker written before they are gone, a
                // start that was cut off here would leave a marker of this release over old data.
                Files.deleteIfExists(marker);
                IoUtil.delete(base.resolve("cluster").toFile(), false);
                IoUtil.delete(base.resolve("archive").toFile(), false);
            }
            Files.createDirectories(base);
            if (!fresh && Files.exists(marker)) {
                String found = Files.readString(marker, StandardCharsets.US_ASCII);
                if (!CONTENT.equals(found)) {
                    throw new IllegalStateException("Cluster directory " + base + " is of another release ("
                            + found.strip() + "; this release writes " + CONTENT.strip() + "). It is not read: "
                            + "start with new directories (RELEASES.md).");
                }
                return;
            }
            if (!fresh && (hasContents(base.resolve("cluster")) || hasContents(base.resolve("archive")))) {
                throw new IllegalStateException("Cluster directory " + base + " has a log or an archive and no "
                        + MARKER + " file: it was written by a release before T-0511. It is not read: start with "
                        + "new directories (RELEASES.md).");
            }
            Files.writeString(marker, CONTENT, StandardCharsets.US_ASCII);
        } catch (final IOException e) {
            throw new UncheckedIOException("Cluster directory " + base + " cannot be checked", e);
        }
    }

    private static boolean hasContents(final Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.findAny().isPresent();
        }
    }
}
