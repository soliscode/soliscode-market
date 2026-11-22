/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0091, T-0092: the ROLE_DRIVEN admin broadcast channel: the `admin-active` process writes, every
/// other reads from the start; CHRONICLE needs its path, AERON its channels, IN_PROCESS and other types
/// are refused.
@Tag("unit")
class AdminBroadcastRoleConfigurationTest {

    private static AdminBroadcastChannel channel(final String type, final String path, final String... profiles) {
        StandardEnvironment env = new StandardEnvironment();
        env.setActiveProfiles(profiles);
        return new AdminBroadcastRoleConfiguration(type, path).adminBroadcastChannel(env,
                new StaticListableBeanFactory().getBeanProvider(VenueAeronClient.class));
    }

    private static void publish(final AdminBroadcastChannel writer) {
        AdminBroadcastFrame.Entry marker = new AdminBroadcastFrame.Entry(
                "venue", AdminBroadcastFrame.TypeTag.ABSENT, new byte[0]);
        byte[] scratch = new byte[256];
        int len = AdminBroadcastFrame.encode(scratch, (byte) AdminCommandType.RESET_VENUE_STATE.wireValue(), 1L, 0L,
                "test", List.of(), "venue reset", List.of(marker));
        writer.publish(scratch, 0, len);
    }

    private static List<Byte> read(final AdminBroadcastChannel channel) {
        List<Byte> types = new ArrayList<>();
        boolean more = true;
        while (more && types.size() < 10) {
            more = channel.poll(record -> types.add(record.commandType()));
        }
        return types;
    }

    @Test
    void theAdminProcessWritesAndTheOthersReadFromTheStart(@TempDir final Path dir) {
        String path = dir.resolve("admin-broadcast").toString();
        try (AdminBroadcastChannel writer = channel("CHRONICLE", path, "admin-active")) {
            publish(writer);
            try (AdminBroadcastChannel reader = channel("chronicle", path, "session-active");
                 AdminBroadcastChannel secondWriter = channel("CHRONICLE", path, "admin-active")) {
                assertThat(read(reader)).as("a reader replays the records before it")
                        .containsExactly((byte) AdminCommandType.RESET_VENUE_STATE.wireValue());
                assertThat(read(secondWriter)).as("a writer starts at the tail").isEmpty();
            }
        }
    }

    @Test
    void chronicleNeedsItsPath() {
        assertThatThrownBy(() -> channel("CHRONICLE", " ")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.admin.broadcast-channel.chronicle-path");
    }

    @Test
    void aeronNeedsItsChannels() {
        assertThatThrownBy(() -> channel("AERON", "")).isInstanceOf(IllegalStateException.class)
                .hasMessage("market.admin.broadcast-channel.type=AERON requires "
                        + "market.admin.broadcast-channel.aeron.broadcast-channel");
    }

    @Test
    void inProcessAndUnknownTypesAreRefused() {
        assertThatThrownBy(() -> channel("IN_PROCESS", "")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("makes no sense in ROLE_DRIVEN mode");
        assertThatThrownBy(() -> channel("KAFKA", "")).isInstanceOf(IllegalStateException.class)
                .hasMessage("Unknown market.admin.broadcast-channel.type='KAFKA'; expected CHRONICLE or AERON.");
    }
}
