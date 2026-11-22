/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommandType;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminCommandRateLimiterTest {

    private SimpleAdminCommand commandWithType(final int type) {
        return new SimpleAdminCommand().withCommandType(type);
    }

    @Test
    @DisplayName("should allow first command within limit")
    void shouldAllowFirstCommandWithinLimit() {
        AdminCommandRateLimiter limiter = new AdminCommandRateLimiter(10);
        assertThat(limiter.isAllowed("conn1", commandWithType(1))).isTrue();
    }

    @Test
    @DisplayName("should allow multiple commands within limit")
    void shouldAllowMultipleCommandsWithinLimit() {
        AdminCommandRateLimiter limiter = new AdminCommandRateLimiter(100);
        for (int i = 0; i < 50; i++) {
            assertThat(limiter.isAllowed("conn1", commandWithType(1))).isTrue();
        }
    }

    @Test
    @DisplayName("should reject command when rate limit exceeded")
    void shouldRejectCommandWhenRateLimitExceeded() {
        AdminCommandRateLimiter limiter = new AdminCommandRateLimiter(2);
        limiter.isAllowed("conn1", commandWithType(1));
        limiter.isAllowed("conn1", commandWithType(1));
        // Third should be rejected (tokens exhausted)
        assertThat(limiter.isAllowed("conn1", commandWithType(1))).isFalse();
    }

    @Test
    @DisplayName("should exempt kill switch commands from rate limit")
    void shouldExemptKillSwitchCommandsFromRateLimit() {
        AdminCommandRateLimiter limiter = new AdminCommandRateLimiter(1);
        // Exhaust rate limit
        limiter.isAllowed("conn1", commandWithType(1));
        limiter.isAllowed("conn1", commandWithType(1));
        // Kill switch types 7, 8, 9 should always pass
        assertThat(limiter.isAllowed("conn1",
            commandWithType(AdminCommandType.KILL_SWITCH_SESSION.wireValue()))).isTrue();
        assertThat(limiter.isAllowed("conn1",
            commandWithType(AdminCommandType.KILL_SWITCH_FIRM.wireValue()))).isTrue();
        assertThat(limiter.isAllowed("conn1",
            commandWithType(AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue()))).isTrue();
    }

    @Test
    @DisplayName("should exempt read only queries from rate limit")
    void shouldExemptReadOnlyQueriesFromRateLimit() {
        AdminCommandRateLimiter limiter = new AdminCommandRateLimiter(1);
        limiter.isAllowed("conn1", commandWithType(1));
        limiter.isAllowed("conn1", commandWithType(1));
        // Read-only queries (type >= 14) are exempt
        assertThat(limiter.isAllowed("conn1",
            commandWithType(AdminCommandType.QUERY_BLOCKED.wireValue()))).isTrue();
        assertThat(limiter.isAllowed("conn1",
            commandWithType(AdminCommandType.QUERY_INSTRUMENT_STATE.wireValue()))).isTrue();
        assertThat(limiter.isAllowed("conn1",
            commandWithType(AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue()))).isTrue();
    }

    @Test
    @DisplayName("should track rate limits per connection")
    void shouldTrackRateLimitsPerConnection() {
        AdminCommandRateLimiter limiter = new AdminCommandRateLimiter(2);
        limiter.isAllowed("conn1", commandWithType(1));
        limiter.isAllowed("conn1", commandWithType(1));
        assertThat(limiter.isAllowed("conn1", commandWithType(1))).isFalse();
        // Different connection should still be allowed
        assertThat(limiter.isAllowed("conn2", commandWithType(1))).isTrue();
    }

    @Test
    @DisplayName("should rate limit state mutating commands types 1 to 6")
    void shouldRateLimitStateMutatingCommandsTypes1to6() {
        AdminCommandRateLimiter limiter = new AdminCommandRateLimiter(1);
        for (int type = 1; type <= 6; type++) {
            AdminCommandRateLimiter perType = new AdminCommandRateLimiter(1);
            perType.isAllowed("c", commandWithType(type));
            perType.isAllowed("c", commandWithType(type));
            assertThat(perType.isAllowed("c", commandWithType(type))).isFalse();
        }
    }

    @Test
    @DisplayName("should rate limit state mutating commands types 10 to 13")
    void shouldRateLimitStateMutatingCommandsTypes10to13() {
        for (int type = 10; type <= 13; type++) {
            AdminCommandRateLimiter perType = new AdminCommandRateLimiter(1);
            perType.isAllowed("c", commandWithType(type));
            perType.isAllowed("c", commandWithType(type));
            assertThat(perType.isAllowed("c", commandWithType(type))).isFalse();
        }
    }
}
