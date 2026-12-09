/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0617 (ADR 067, sections 2 and 7): a gateway's RFQ directory: where it is, its refusals, and its position
/// file's order on a new log (the position 0 forced before the new log's incarnation is written).
@Tag("unit")
class RfqGatewayDirTest {

    private static final RfqClusterSettings.Mode MODE = RfqClusterSettings.Mode.REMOTE;

    @TempDir
    Path dir;

    /// The slots, recording each write and force in order.
    private static final class RecordingSlots implements RfqGatewayDir.Slots {
        final List<String> writes = new ArrayList<>();
        long reported;
        long incarnation;
        boolean closed;

        @Override
        public long reported() {
            return reported;
        }

        @Override
        public void reported(final long position) {
            reported = position;
            writes.add("reported " + position);
        }

        @Override
        public long incarnation() {
            return incarnation;
        }

        @Override
        public void incarnation(final long firstIncarnation) {
            incarnation = firstIncarnation;
            writes.add("incarnation " + firstIncarnation);
        }

        @Override
        public void force() {
            writes.add("force");
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static StandardEnvironment env(final Map<String, Object> keys) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", keys));
        return env;
    }

    @Test
    @DisplayName("on a new log the position 0 is forced before the log's incarnation is written")
    void onANewLogThePositionZeroIsForcedFirst() {
        RecordingSlots slots = new RecordingSlots();
        slots.reported = 40L;
        slots.incarnation = 0x51L;
        try (RfqGatewayDir gateway = new RfqGatewayDir(slots)) {
            assertThat(gateway.startPosition(0x51L)).as("this log's position").isEqualTo(40L);
            assertThat(slots.writes).isEmpty();

            assertThat(gateway.startPosition(0x99L)).as("another log: to the output's end")
                    .isEqualTo(RfqGatewayDir.TO_THE_END);
            assertThat(slots.writes).containsExactly("reported 0", "force", "incarnation 153", "force");

            gateway.logIs(0x99L);
            assertThat(slots.writes).as("the same log again: nothing written").hasSize(4);
            assertThat(gateway.startPosition(0L)).as("an output with no record").isZero();
            gateway.reported(7L);
            assertThat(slots.reported).isEqualTo(7L);
        }
        assertThat(slots.closed).isTrue();
    }

    @Test
    @DisplayName("a fresh file reads to the output's end and keeps the log met")
    void aFreshFileReadsToTheEnd() {
        try (RfqGatewayDir gateway = RfqGatewayDir.open(dir.resolve("fresh").toString())) {
            assertThat(gateway.startPosition(0x51L)).isEqualTo(RfqGatewayDir.TO_THE_END);
            gateway.reported(12L);
        }
        try (RfqGatewayDir gateway = RfqGatewayDir.open(dir.resolve("fresh").toString())) {
            assertThat(gateway.startPosition(0x51L)).isEqualTo(12L);
        }
        try (RfqGatewayDir gateway = RfqGatewayDir.open(dir.resolve("fresh").toString())) {
            assertThat(gateway.startPosition(0x52L)).isEqualTo(RfqGatewayDir.TO_THE_END);
        }
    }

    @Test
    @DisplayName("a directory holding an RFQ journal or command log of an earlier release refuses the start")
    void anEarlierJournalOrCommandLogRefusesTheStart() throws Exception {
        Files.createDirectories(dir.resolve("journal/events"));
        assertThatThrownBy(() -> RfqGatewayDir.open(dir.resolve("journal").toString()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("RFQ journal of an earlier release")
                .hasMessageContaining("move " + dir.resolve("journal").toAbsolutePath() + " away");
        Files.createDirectories(dir.resolve("log/commands"));
        assertThatThrownBy(() -> RfqGatewayDir.open(dir.resolve("log").toString()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("command log of an earlier release")
                .hasMessageContaining("move " + dir.resolve("log").toAbsolutePath() + " away");
    }

    @Test
    @DisplayName("the directory is where the orchestrator names, else beside the event log, else refused")
    void theDirectory() {
        StandardEnvironment named = env(Map.of(RfqGatewayDir.GATEWAY_DIR, "/g"));
        assertThat(RfqGatewayDir.root(named, MODE, "/log")).isEqualTo("/g");
        assertThat(RfqGatewayDir.root(env(Map.of()), MODE, "/log")).isEqualTo("/log-rfq");
        assertThatThrownBy(() -> RfqGatewayDir.root(env(Map.of()), MODE, " "))
                .hasMessageContaining("needs a directory");
        assertThatThrownBy(() -> RfqGatewayDir.root(env(Map.of()), MODE, null))
                .hasMessageContaining("needs a directory");
    }

    @Test
    @DisplayName("market.rfq.cluster.journal-path refuses the start, naming market.rfq.cluster.gateway-dir")
    void theJournalPathRefusesTheStart() {
        StandardEnvironment old = env(Map.of(RfqGatewayDir.JOURNAL_PATH, "/j"));
        assertThatThrownBy(() -> RfqGatewayDir.root(old, MODE, "/log")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.rfq.cluster.journal-path was replaced by market.rfq.cluster.gateway-dir");
    }
}
