package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import quickfix.SessionID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/// Tests for `KillSwitchNotifier` — verifies that notifications are sent without
/// throwing even when no QFJ session is active (SessionNotFound is caught internally).
@Tag("unit")
class KillSwitchNotifierTest {

    private static final SessionID SESSION_ID =
            new SessionID("FIX.4.4", "MARKET", "CLIENT1");

    @Test
    void notifyKillSwitchActivated_doesNotThrow_whenSessionAbsent() {
        KillSwitchNotifier notifier = new KillSwitchNotifier(null);

        assertDoesNotThrow(() ->
                notifier.notifyKillSwitchActivated(SESSION_ID, "session FIRM1/CLIENT1"));
    }

    @Test
    void notifyKillSwitchReleased_doesNotThrow_whenSessionAbsent() {
        KillSwitchNotifier notifier = new KillSwitchNotifier(null);

        assertDoesNotThrow(() ->
                notifier.notifyKillSwitchReleased(SESSION_ID, "session FIRM1/CLIENT1"));
    }

    @Test
    void notifyKillSwitchActivated_withServerSession_doesNotThrow() {
        KillSwitchNotifier notifier = new KillSwitchNotifier(SESSION_ID);

        assertDoesNotThrow(() ->
                notifier.notifyKillSwitchActivated(SESSION_ID, "firm FIRM1"));
    }

    @Test
    void notifyKillSwitchReleased_withServerSession_doesNotThrow() {
        KillSwitchNotifier notifier = new KillSwitchNotifier(SESSION_ID);

        assertDoesNotThrow(() ->
                notifier.notifyKillSwitchReleased(SESSION_ID, "firm FIRM1"));
    }
}
