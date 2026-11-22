/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0295: an Artio engine thread that waits too long (on the archiver's idle strategy) is
/// reported once per wait, with the media driver's counters.
@Tag("unit")
class ArchiverStallReporterTest {

    private static final long JUST_UNDER = ArchiverStallReporter.REPORT_AFTER_NANOS - 1;

    private final AtomicLong now = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
    private final ArchiverStallReporter reporter = new ArchiverStallReporter("oe-engine", () -> "", now::get);

    @Test
    @DisplayName("a short wait is not reported")
    void aShortWaitIsNotReported() {
        reporter.idle();
        now.addAndGet(JUST_UNDER);
        reporter.idle();
        assertThat(reporter.reportedOnThisThread()).isFalse();
    }

    @Test
    @DisplayName("a wait of the report limit is reported once")
    void aWaitOfTheReportLimitIsReportedOnce() {
        reporter.idle();
        now.addAndGet(ArchiverStallReporter.REPORT_AFTER_NANOS);
        reporter.idle();
        assertThat(reporter.reportedOnThisThread()).isTrue();
        now.addAndGet(ArchiverStallReporter.REPORT_AFTER_NANOS);
        reporter.idle();
        assertThat(reporter.reportedOnThisThread()).as("still the same wait").isTrue();
    }

    @Test
    @DisplayName("a reset ends the wait")
    void aResetEndsTheWait() {
        reporter.idle();
        now.addAndGet(JUST_UNDER);
        reporter.reset();
        reporter.idle();
        now.addAndGet(JUST_UNDER);
        reporter.idle();
        assertThat(reporter.reportedOnThisThread()).isFalse();
    }

    @Test
    @DisplayName("work done ends the wait and idling without work does not start one")
    void workDoneEndsTheWaitAndIdlingWithoutWorkDoesNotStartOne() {
        reporter.idle();
        now.addAndGet(JUST_UNDER);
        reporter.idle(1);
        reporter.idle();
        now.addAndGet(JUST_UNDER);
        reporter.idle();
        assertThat(reporter.reportedOnThisThread()).isFalse();
        reporter.reset();
        for (int i = 0; i < 3; i++) {
            reporter.idle(0);
            now.addAndGet(ArchiverStallReporter.REPORT_AFTER_NANOS);
        }
        reporter.idle();
        assertThat(reporter.reportedOnThisThread())
                .as("an agent loop idling without work is not a wait; the wait starts at the first idle()").isFalse();
    }

    @Test
    @DisplayName("each thread has its own wait")
    void eachThreadHasItsOwnWait() throws Exception {
        reporter.idle();
        now.addAndGet(ArchiverStallReporter.REPORT_AFTER_NANOS);
        boolean[] otherReported = new boolean[1];
        Thread other = new Thread(() -> {
            reporter.idle();
            otherReported[0] = reporter.reportedOnThisThread();
        });
        other.start();
        other.join();
        assertThat(otherReported[0]).isFalse();
    }
}
