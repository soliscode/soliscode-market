/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0511 — the format marker of a member's directory: directories of another release are refused
/// before the cluster reads one entry of them.
@Tag("unit")
class ClusterDirectoryFormatTest {

    @TempDir
    private Path base;

    @Test
    @DisplayName("a new directory is marked, and the marked directory is accepted again with its log")
    void aNewDirectoryIsMarkedAndAcceptedAgain() throws IOException {
        Path member = base.resolve("member-0");

        ClusterDirectoryFormat.check(member.toFile(), false);

        Path marker = member.resolve(ClusterDirectoryFormat.MARKER);
        assertThat(Files.readString(marker, StandardCharsets.US_ASCII))
                .isEqualTo("market-cluster-format=" + ClusterDirectoryFormat.DIRECTORY_FORMAT + "\n");
        Files.createDirectories(member.resolve("cluster"));
        Files.writeString(member.resolve("cluster").resolve("recording.log"), "log");
        ClusterDirectoryFormat.check(member.toFile(), false);
        assertThat(marker).exists();
    }

    @Test
    @DisplayName("a directory with a log or an archive and no marker, as a release before T-0511 left it, is refused")
    void aDirectoryOfAReleaseBeforeTheMarkerIsRefused() throws IOException {
        for (final String written : new String[] {"cluster", "archive"}) {
            Path member = base.resolve("old-" + written);
            Files.createDirectories(member.resolve(written));
            Files.writeString(member.resolve(written).resolve("recording.log"), "a log of master");

            assertThatThrownBy(() -> ClusterDirectoryFormat.check(member.toFile(), false))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("no " + ClusterDirectoryFormat.MARKER + " file")
                    .hasMessageContaining("new directories");
            assertThat(member.resolve(ClusterDirectoryFormat.MARKER)).as("nothing was written").doesNotExist();
        }
    }

    @Test
    @DisplayName("a directory with empty cluster and archive directories and no marker is new")
    void emptyDirectoriesAreNew() throws IOException {
        Path member = base.resolve("empty");
        Files.createDirectories(member.resolve("cluster"));
        Files.createDirectories(member.resolve("archive"));

        ClusterDirectoryFormat.check(member.toFile(), false);

        assertThat(member.resolve(ClusterDirectoryFormat.MARKER)).exists();
    }

    @Test
    @DisplayName("a marker of another format is refused, and the directory is left as it was")
    void aMarkerOfAnotherFormatIsRefused() throws IOException {
        Path member = base.resolve("other");
        Files.createDirectories(member);
        Path marker = member.resolve(ClusterDirectoryFormat.MARKER);
        Files.writeString(marker, "market-cluster-format=99\n", StandardCharsets.US_ASCII);

        assertThatThrownBy(() -> ClusterDirectoryFormat.check(member.toFile(), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market-cluster-format=99")
                .hasMessageContaining("another release");
        assertThat(Files.readString(marker, StandardCharsets.US_ASCII)).isEqualTo("market-cluster-format=99\n");
    }

    @Test
    @DisplayName("a directory of master before T-0533, whose output was never recorded, is refused")
    void aDirectoryOfTheReleaseBeforeTheRecordedOutputIsRefused() throws IOException {
        Path member = base.resolve("t-0511");
        Files.createDirectories(member.resolve("cluster"));
        Files.createDirectories(member.resolve("archive"));
        Files.writeString(member.resolve("cluster").resolve("recording.log"), "a log of T-0511");
        Path marker = member.resolve(ClusterDirectoryFormat.MARKER);
        Files.writeString(marker, "market-cluster-format=1\n", StandardCharsets.US_ASCII); // as T-0511 wrote it

        assertThatThrownBy(() -> ClusterDirectoryFormat.check(member.toFile(), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market-cluster-format=1")
                .hasMessageContaining("this release writes market-cluster-format="
                        + ClusterDirectoryFormat.DIRECTORY_FORMAT)
                .hasMessageContaining("new directories");
        assertThat(Files.readString(marker, StandardCharsets.US_ASCII)).isEqualTo("market-cluster-format=1\n");
        assertThat(member.resolve("cluster").resolve("recording.log")).as("nothing is touched").exists();
    }

    @Test
    @DisplayName("T-0520: a directory of master before the client block (format 2) is refused, and not touched")
    void aDirectoryOfTheReleaseBeforeTheClientBlockIsRefused() throws IOException {
        Path member = base.resolve("t-0533");
        Files.createDirectories(member.resolve("cluster"));
        Files.writeString(member.resolve("cluster").resolve("recording.log"), "a log of T-0533");
        Path marker = member.resolve(ClusterDirectoryFormat.MARKER);
        Files.writeString(marker, "market-cluster-format=2\n", StandardCharsets.US_ASCII); // as T-0533 wrote it

        assertThatThrownBy(() -> ClusterDirectoryFormat.check(member.toFile(), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market-cluster-format=2")
                .hasMessageContaining("this release writes market-cluster-format=9")
                .hasMessageContaining("new directories");
        assertThat(Files.readString(marker, StandardCharsets.US_ASCII)).isEqualTo("market-cluster-format=2\n");
        assertThat(member.resolve("cluster").resolve("recording.log")).as("nothing is touched").exists();
    }

    @Test
    @DisplayName("T-0539: a directory of master before a cancel of all reported each order (format 3) is refused")
    void aDirectoryOfTheReleaseBeforeTheCancelAllFixIsRefused() throws IOException {
        Path member = base.resolve("t-0520");
        Files.createDirectories(member.resolve("cluster"));
        Files.writeString(member.resolve("cluster").resolve("recording.log"), "a log of T-0520");
        Path marker = member.resolve(ClusterDirectoryFormat.MARKER);
        Files.writeString(marker, "market-cluster-format=3\n", StandardCharsets.US_ASCII); // as T-0520 wrote it

        assertThatThrownBy(() -> ClusterDirectoryFormat.check(member.toFile(), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market-cluster-format=3")
                .hasMessageContaining("this release writes market-cluster-format=9")
                .hasMessageContaining("new directories");
        assertThat(Files.readString(marker, StandardCharsets.US_ASCII)).isEqualTo("market-cluster-format=3\n");
        assertThat(member.resolve("cluster").resolve("recording.log")).as("nothing is touched").exists();
    }

    @Test
    @DisplayName("T-0543: a directory of master before the shard gave the epochs (format 4) is refused")
    void aDirectoryOfTheReleaseBeforeTheGivenEpochsIsRefused() throws IOException {
        Path member = base.resolve("t-0539");
        Files.createDirectories(member.resolve("cluster"));
        Files.writeString(member.resolve("cluster").resolve("recording.log"), "a log of T-0539");
        Path marker = member.resolve(ClusterDirectoryFormat.MARKER);
        Files.writeString(marker, "market-cluster-format=4\n", StandardCharsets.US_ASCII); // as T-0539 wrote it

        assertThat(ClusterDirectoryFormat.DIRECTORY_FORMAT).isEqualTo(9);
        assertThatThrownBy(() -> ClusterDirectoryFormat.check(member.toFile(), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market-cluster-format=4")
                .hasMessageContaining("this release writes market-cluster-format=9")
                .hasMessageContaining("new directories");
        assertThat(Files.readString(marker, StandardCharsets.US_ASCII)).isEqualTo("market-cluster-format=4\n");
        assertThat(member.resolve("cluster").resolve("recording.log")).as("nothing is touched").exists();
    }

    @Test
    @DisplayName("T-0522: a directory of master before the 32-bit sessions (format 5) is refused")
    void aDirectoryOfTheReleaseBeforeTheWideSessionsIsRefused() throws IOException {
        Path member = base.resolve("t-0543");
        Files.createDirectories(member.resolve("cluster"));
        Files.writeString(member.resolve("cluster").resolve("recording.log"), "a log of T-0543");
        Path marker = member.resolve(ClusterDirectoryFormat.MARKER);
        Files.writeString(marker, "market-cluster-format=5\n", StandardCharsets.US_ASCII); // as T-0543 wrote it

        assertThatThrownBy(() -> ClusterDirectoryFormat.check(member.toFile(), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market-cluster-format=5")
                .hasMessageContaining("this release writes market-cluster-format=9")
                .hasMessageContaining("new directories");
        assertThat(member.resolve("cluster").resolve("recording.log")).as("nothing is touched").exists();
    }

    @Test
    @DisplayName("T-0524: a directory of master before the reference prices in the output (format 6) is refused")
    void aDirectoryOfTheReleaseBeforeTheReferencePricesIsRefused() throws IOException {
        Path member = base.resolve("t-0522");
        Files.createDirectories(member.resolve("cluster"));
        Files.writeString(member.resolve("cluster").resolve("recording.log"), "a log of T-0522");
        Path marker = member.resolve(ClusterDirectoryFormat.MARKER);
        Files.writeString(marker, "market-cluster-format=6\n", StandardCharsets.US_ASCII); // as T-0522 wrote it

        assertThatThrownBy(() -> ClusterDirectoryFormat.check(member.toFile(), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market-cluster-format=6")
                .hasMessageContaining("this release writes market-cluster-format=9")
                .hasMessageContaining("new directories");
        assertThat(member.resolve("cluster").resolve("recording.log")).as("nothing is touched").exists();
    }

    @Test
    @DisplayName("T-0606: a directory of master before the fills carry their order (format 7) is refused")
    void aDirectoryOfTheReleaseBeforeTheFillsCarryTheirOrderIsRefused() throws IOException {
        Path member = base.resolve("t-0524");
        Files.createDirectories(member.resolve("cluster"));
        Files.writeString(member.resolve("cluster").resolve("recording.log"), "a log of T-0524");
        Path marker = member.resolve(ClusterDirectoryFormat.MARKER);
        Files.writeString(marker, "market-cluster-format=7\n", StandardCharsets.US_ASCII); // as T-0524 wrote it

        assertThatThrownBy(() -> ClusterDirectoryFormat.check(member.toFile(), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market-cluster-format=7")
                .hasMessageContaining("this release writes market-cluster-format=9")
                .hasMessageContaining("new directories");
        assertThat(member.resolve("cluster").resolve("recording.log")).as("nothing is touched").exists();
    }

    @Test
    @DisplayName("T-0617: a directory of master before RFQ's records carried the basis and the cut's id (format 8)"
            + " is refused")
    void aDirectoryOfTheReleaseBeforeTheRfqCutIdsIsRefused() throws IOException {
        Path member = base.resolve("t-0606");
        Files.createDirectories(member.resolve("cluster"));
        Files.writeString(member.resolve("cluster").resolve("recording.log"), "a log of T-0614");
        Path marker = member.resolve(ClusterDirectoryFormat.MARKER);
        Files.writeString(marker, "market-cluster-format=8\n", StandardCharsets.US_ASCII); // as T-0606 wrote it

        assertThat(ClusterDirectoryFormat.DIRECTORY_FORMAT).isEqualTo(9);
        assertThatThrownBy(() -> ClusterDirectoryFormat.check(member.toFile(), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market-cluster-format=8")
                .hasMessageContaining("this release writes market-cluster-format=9")
                .hasMessageContaining("new directories");
        assertThat(Files.readString(marker, StandardCharsets.US_ASCII)).isEqualTo("market-cluster-format=8\n");
        assertThat(member.resolve("cluster").resolve("recording.log")).as("nothing is touched").exists();
    }

    @Test
    @DisplayName("a fresh start deletes the old log and archive, and only then marks the directory")
    void aFreshStartMarksTheDirectory() throws IOException {
        Path member = base.resolve("fresh");
        Files.createDirectories(member.resolve("cluster"));
        Files.writeString(member.resolve("cluster").resolve("recording.log"), "a log of master");
        Files.writeString(member.resolve(ClusterDirectoryFormat.MARKER), "market-cluster-format=99\n",
                StandardCharsets.US_ASCII);

        ClusterDirectoryFormat.check(member.toFile(), true);

        assertThat(Files.readString(member.resolve(ClusterDirectoryFormat.MARKER), StandardCharsets.US_ASCII))
                .isEqualTo("market-cluster-format=" + ClusterDirectoryFormat.DIRECTORY_FORMAT + "\n");
        assertThat(member.resolve("cluster")).as("the old log is gone before the marker says this release")
                .doesNotExist();
        ClusterDirectoryFormat.check(member.toFile(), false);
    }
}
