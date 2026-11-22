/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.time;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.springframework.context.ApplicationContext;

import com.soliscode.market.api.ScaledVenueClock;
import com.soliscode.market.api.VenueClock;

/// T-0218 — the fixed venue clock system tests run on, so that a run does not depend on the
/// time of day it starts.
///
/// [#install] sets two system properties for the JVM, once: `market.clock.start` (the fixed
/// [#START]) and `market.clock.anchor` (now). Every venue context started in the JVM afterwards
/// reads them and so runs on the same custom clock: it reads [#START] when the JVM's tests
/// begin and advances at real speed. A venue started in a child process is given the same two
/// values with [#jvmArgs] (or, where the command line is not ours, [#javaToolOptions]), and
/// reads the same time.
///
/// A test moves a venue's clock with [#advance] or [#setTime] and must put it back with
/// [#reset] when it is done, because venue contexts are shared between test classes.
///
/// Set `-Dmarket.test.clock=system` to run the tests on the system clock instead.
public final class VenueTestClock {

    /// The venue time at which a test JVM starts: a Monday, mid-session in UTC and before the
    /// open in New York, hours from every default schedule boundary.
    public static final Instant START = Instant.parse("2026-01-05T12:00:00Z");

    private static final String START_PROPERTY = "market.clock.start";
    private static final String ANCHOR_PROPERTY = "market.clock.anchor";

    private VenueTestClock() {
    }

    /// Puts this JVM's venues on the fixed test clock, unless `market.test.clock=system` or a
    /// clock is already configured through system properties.
    public static synchronized void install() {
        if ("system".equals(System.getProperty("market.test.clock"))
                || System.getProperty(START_PROPERTY) != null
                || System.getProperty("market.clock.offset") != null) {
            return;
        }
        System.setProperty(START_PROPERTY, START.toString());
        System.setProperty(ANCHOR_PROPERTY, Instant.ofEpochMilli(System.currentTimeMillis()).toString());
    }

    /// Whether this JVM's venues run on the fixed test clock.
    ///
    /// @return `true` once [#install] has set it
    public static boolean isInstalled() {
        return System.getProperty(START_PROPERTY) != null && System.getProperty(ANCHOR_PROPERTY) != null;
    }

    /// The JVM arguments that put a child venue process on this JVM's test clock, and (T-0262) in
    /// this JVM's temporary folder: the system-test forks run with one of their own, removed after
    /// the run, and a child venue's working files go there too.
    ///
    /// @return `-D` arguments
    public static List<String> jvmArgs() {
        List<String> args = new ArrayList<>();
        String start = System.getProperty(START_PROPERTY);
        String anchor = System.getProperty(ANCHOR_PROPERTY);
        if (start != null && anchor != null) {
            args.add("-D" + START_PROPERTY + "=" + start);
            args.add("-D" + ANCHOR_PROPERTY + "=" + anchor);
        }
        String tmp = System.getProperty("java.io.tmpdir");
        if (tmp != null && !tmp.isBlank()) {
            args.add("-Djava.io.tmpdir=" + tmp);
        }
        return List.copyOf(args);
    }

    /// [#jvmArgs] as a `JAVA_TOOL_OPTIONS` value, for a launcher that starts the venue's JVMs
    /// itself: the variable is inherited by every JVM below it.
    ///
    /// @return the value
    public static String javaToolOptions() {
        return String.join(" ", jvmArgs());
    }

    /// The custom clock of the venue running in `venue`.
    ///
    /// @param venue a venue's application context
    /// @return its clock
    /// @throws IllegalStateException if the venue runs on the system clock
    public static ScaledVenueClock of(final ApplicationContext venue) {
        VenueClock clock = venue.getBean(VenueClock.class);
        if (clock instanceof ScaledVenueClock scaled) {
            return scaled;
        }
        throw new IllegalStateException("The venue runs on the system clock; it cannot be moved"
                + " (is -Dmarket.test.clock=system set?)");
    }

    /// Moves the clock of every given venue context forward by `duration`. The contexts of one
    /// venue (a primary and its relay, say) must all be given, so they stay on one time.
    ///
    /// @param duration how far to move
    /// @param venues the venue's contexts
    public static void advance(final Duration duration, final ApplicationContext... venues) {
        for (final ApplicationContext venue : venues) {
            of(venue).advance(duration);
        }
    }

    /// Sets the clock of every given venue context to `time`.
    ///
    /// @param time the venue time
    /// @param venues the venue's contexts
    public static void setTime(final Instant time, final ApplicationContext... venues) {
        for (final ApplicationContext venue : venues) {
            of(venue).setTime(time);
        }
    }

    /// Puts the clock of every given venue context back where it would be had no test moved it.
    ///
    /// @param venues the venue's contexts
    public static void reset(final ApplicationContext... venues) {
        for (final ApplicationContext venue : venues) {
            if (venue.getBean(VenueClock.class) instanceof ScaledVenueClock scaled) {
                scaled.reset();
            }
        }
    }
}
