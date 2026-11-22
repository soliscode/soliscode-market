/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

import com.soliscode.market.test.time.VenueTestClock;

/// T-0218 — puts every venue the system tests start on the fixed test clock, before any test
/// class loads. See [VenueTestClock].
public final class VenueTestClockListener implements LauncherSessionListener {

    /// Creates the listener (JUnit instantiates it through `META-INF/services`).
    public VenueTestClockListener() {
    }

    @Override
    public void launcherSessionOpened(final LauncherSession session) {
        VenueTestClock.install();
    }
}
