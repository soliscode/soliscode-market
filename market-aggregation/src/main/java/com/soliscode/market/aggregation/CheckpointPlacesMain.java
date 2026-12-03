/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.cluster.OutputRecordingScan.Place;

/// T-0539 (ADR 055, section 7) — the operator's command line that lists the checkpoints of a
/// replica's directory with their places: `CheckpointPlacesMain <the replica's directory>`.
///
/// After a shard's log is restored from a save, a replica's reader stops at the fork and names the
/// fork's boundary, a log position of that shard. The operator removes the checkpoints whose place
/// in that shard is past the boundary, and the replica starts from the newest that is left. This
/// lists each checkpoint's file with, for each shard, the record number and the log position of
/// its place. A checkpoint that fails its checks is listed as refused.
///
/// It reads the files and changes nothing.
public final class CheckpointPlacesMain {

    private static final Logger LOG = LoggerFactory.getLogger(CheckpointPlacesMain.class);

    private CheckpointPlacesMain() {
    }

    /// Lists a directory's checkpoints.
    ///
    /// @param args the replica's directory
    public static void main(final String[] args) {
        if (args.length != 1) {
            throw new IllegalArgumentException("usage: CheckpointPlacesMain <the replica's directory>");
        }
        list(Path.of(args[0]), line -> LOG.info("{}", line));
    }

    /// Writes one line for each checkpoint of a directory, oldest first.
    ///
    /// @param directory the replica's directory
    /// @param out receives the lines
    /// @return how many checkpoints were listed
    static int list(final Path directory, final Consumer<String> out) {
        Map<Long, Path> checkpoints = new CheckpointStore(directory, Duration.ZERO).checkpoints();
        for (final Path file : checkpoints.values()) {
            StringBuilder line = new StringBuilder(String.valueOf(file.getFileName()));
            try {
                CheckpointFile.Heading heading = CheckpointFile.heading(file);
                List<Place> places = heading.places();
                for (int shard = 0; shard < places.size(); shard++) {
                    Place place = places.get(shard);
                    line.append("  shard ").append(shard).append(": ");
                    if (place == null) {
                        line.append("no place");
                    } else {
                        line.append("record ").append(place.recordNumber()).append(", log position ")
                                .append(place.logPosition()).append(", incarnation ")
                                .append(Long.toHexString(place.incarnation()));
                    }
                }
                heading.incompleteFrom().forEach((shard, record) -> line.append("  incomplete from shard ")
                        .append(shard).append(" record ").append(record));
            } catch (final AggregationException e) {
                line.append("  REFUSED: ").append(e.getMessage());
            }
            out.accept(line.toString());
        }
        return checkpoints.size();
    }
}
