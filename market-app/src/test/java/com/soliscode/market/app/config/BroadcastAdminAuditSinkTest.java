/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.admin.AdminAuditSink;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.admin.SimpleAdminResponse;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.Principal;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0192 — the admin router's audit records reach the admin broadcast as `ADMIN_AUDIT` frames
/// carrying the principal, roles, reason and the command's target and outcome.
class BroadcastAdminAuditSinkTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("a routed mutation is published as an admin audit frame")
    void aRoutedMutationIsPublishedAsAnAdminAuditFrame() {
        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_790_000_000_000L), ZoneOffset.UTC);
        try (AdminBroadcastChannel channel = new AdminBroadcastChannel(dir.resolve("admin").toString(), true)) {
            new BroadcastAdminAuditSink(channel, clock).record(new SimpleAdminCommand()
                    .withCommandType(AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue())
                    .withAccountId(12).withCorrelationId(77L)
                    .withPrincipal(new Principal("alice", Set.of("VENUE_OPERATOR", "RISK"), "rest:10.0.0.1"))
                    .withReason("runaway algo"), SimpleAdminResponse.ok(77L, 0L));

            AdminBroadcastFrame.Decoded[] read = new AdminBroadcastFrame.Decoded[1];
            assertThat(channel.poll(frame -> read[0] = frame)).isTrue();
            AdminBroadcastFrame.Decoded frame = read[0];
            assertThat(frame.commandType() & 0xFF).isEqualTo(AdminCommandType.ADMIN_AUDIT.wireValue());
            assertThat(frame.correlationId()).isEqualTo(77L);
            assertThat(frame.wallClockNanos()).isEqualTo(1_790_000_000_000L * 1_000_000L);
            assertThat(frame.principalName()).isEqualTo("alice");
            assertThat(frame.principalRoles()).containsExactly("RISK", "VENUE_OPERATOR");
            assertThat(frame.reason()).isEqualTo("runaway algo");
            Map<String, String> entries = new HashMap<>();
            for (final AdminBroadcastFrame.Entry entry : frame.entries()) {
                entries.put(entry.keyName(), entry.typeTag() == AdminBroadcastFrame.TypeTag.LONG
                        ? Long.toString(entry.asLong()) : entry.asString());
            }
            assertThat(entries).containsEntry("command", "KILL_SWITCH_ACCOUNT")
                    .containsEntry("commandType", Integer.toString(AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue()))
                    .containsEntry("accountId", "12").containsEntry("status", "OK");
        }
    }

    @Test
    @DisplayName("only the broadcast writer audits")
    void onlyTheBroadcastWriterAudits() {
        java.time.Clock utc = java.time.Clock.systemUTC();
        try (AdminBroadcastChannel channel = new AdminBroadcastChannel(dir.resolve("w").toString(), true)) {
            assertThat(AdminConfiguration.adminAuditSink(channel, "PRIMARY", new StandardEnvironment(), utc))
                    .isInstanceOf(BroadcastAdminAuditSink.class);
            StandardEnvironment adminActive = new StandardEnvironment();
            adminActive.setActiveProfiles("admin-active");
            assertThat(AdminConfiguration.adminAuditSink(channel, "", adminActive, utc))
                    .isInstanceOf(BroadcastAdminAuditSink.class);
            assertThat(AdminConfiguration.adminAuditSink(channel, "TAILER", new StandardEnvironment(), utc))
                    .isSameAs(AdminAuditSink.NONE);
        }
        assertThat(AdminConfiguration.adminAuditSink(null, "PRIMARY", new StandardEnvironment(), utc))
                .isSameAs(AdminAuditSink.NONE);
    }
}
