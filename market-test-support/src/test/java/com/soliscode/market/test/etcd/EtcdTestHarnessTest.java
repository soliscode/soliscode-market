/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.etcd;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Finding the etcd binary, and the health wait's failures, without etcd.
@Tag("unit")
class EtcdTestHarnessTest {

    @Test
    void theFirstExecutableOnThePathIsFound(@TempDir final Path root) throws IOException {
        Path empty = Files.createDirectory(root.resolve("empty"));
        Path notExecutable = Files.createDirectory(root.resolve("plain"));
        Files.createFile(notExecutable.resolve("etcd"));
        Path bin = Files.createDirectory(root.resolve("bin"));
        Path etcd = executable(bin.resolve("etcd"));
        String path = String.join(File.pathSeparator, empty.toString(), "", notExecutable.toString(),
                bin.toString());

        assertThat(EtcdTestHarness.findBinary(path, List.of())).contains(etcd);
    }

    @Test
    void theFallbacksAreTriedAfterThePath(@TempDir final Path root) throws IOException {
        Path fallback = executable(root.resolve("etcd-fallback"));

        assertThat(EtcdTestHarness.findBinary(root.toString(), List.of(root.resolve("missing").toString(),
                fallback.toString()))).contains(fallback);
        assertThat(EtcdTestHarness.findBinary(null, List.of(fallback.toString()))).contains(fallback);
        assertThat(EtcdTestHarness.findBinary(null, List.of(root.resolve("missing").toString()))).isEmpty();
    }

    @Test
    void anEtcdThatExitsBeforeItIsHealthyFailsTheStart() {
        Process process = mock(Process.class);
        when(process.isAlive()).thenReturn(false);
        when(process.exitValue()).thenReturn(2);

        assertThatThrownBy(() -> EtcdTestHarness.waitForHealth("http://127.0.0.1:1", process,
                Duration.ofSeconds(5)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("etcd exited with code 2 before reporting healthy");
        verify(process).destroy();
    }

    @Test
    void anEtcdNotHealthyInTimeIsDestroyed() {
        Process process = mock(Process.class);
        when(process.isAlive()).thenReturn(true);

        assertThatThrownBy(() -> EtcdTestHarness.waitForHealth("http://127.0.0.1:1", process,
                Duration.ofMillis(100)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("etcd did not report healthy within PT0.1S (lastError=");
        verify(process).destroy();
    }

    @Test
    void anInterruptedWaitDestroysEtcdAndKeepsTheInterrupt() {
        Process process = mock(Process.class);
        when(process.isAlive()).thenReturn(true);
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> EtcdTestHarness.waitForHealth("http://127.0.0.1:1", process,
                    Duration.ofSeconds(5)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("Interrupted");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify(process).destroy();
        } finally {
            Thread.interrupted();
        }
    }

    private static Path executable(final Path file) throws IOException {
        Files.createFile(file);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
        return file;
    }
}
