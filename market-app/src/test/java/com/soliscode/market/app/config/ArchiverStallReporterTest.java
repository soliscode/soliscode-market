package com.soliscode.market.app.config;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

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
    void aShortWait_isNotReported() {
        reporter.idle();
        now.addAndGet(JUST_UNDER);
        reporter.idle();
        assertThat(reporter.reportedOnThisThread()).isFalse();
    }

    @Test
    void aWaitOfTheReportLimit_isReported_once() {
        reporter.idle();
        now.addAndGet(ArchiverStallReporter.REPORT_AFTER_NANOS);
        reporter.idle();
        assertThat(reporter.reportedOnThisThread()).isTrue();
        now.addAndGet(ArchiverStallReporter.REPORT_AFTER_NANOS);
        reporter.idle();
        assertThat(reporter.reportedOnThisThread()).as("still the same wait").isTrue();
    }

    @Test
    void aReset_endsTheWait() {
        reporter.idle();
        now.addAndGet(JUST_UNDER);
        reporter.reset();
        reporter.idle();
        now.addAndGet(JUST_UNDER);
        reporter.idle();
        assertThat(reporter.reportedOnThisThread()).isFalse();
    }

    @Test
    void workDone_endsTheWait_andIdlingWithoutWorkDoesNotStartOne() {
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
    void eachThread_hasItsOwnWait() throws Exception {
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
