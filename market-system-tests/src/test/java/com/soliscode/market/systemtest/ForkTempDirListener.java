/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

/// T-0262 — creates the fork's temporary folder before any test runs. Each system-test fork runs
/// with `java.io.tmpdir` under `target/system-test-tmp` (the module's `pom.xml`), so that what
/// the venues and tests it starts leave behind, killed child processes included, is in one place
/// the build removes after the run, not in the machine's temporary folder.
public final class ForkTempDirListener implements LauncherSessionListener {

    /// Creates the listener (JUnit instantiates it through `META-INF/services`).
    public ForkTempDirListener() {
    }

    @Override
    public void launcherSessionOpened(final LauncherSession session) {
        String tmp = System.getProperty("java.io.tmpdir");
        if (tmp == null || tmp.isBlank()) {
            return;
        }
        try {
            Files.createDirectories(Path.of(tmp));
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot create the fork's temporary folder " + tmp, e);
        }
    }
}
