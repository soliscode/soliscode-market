/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0423: `CommandLogInstrumentGroupService.deleteGroup` refuses an unknown group, the DEFAULT group,
/// a group with instruments and a request that fails ingress, publishing nothing; otherwise it
/// publishes the deletion and applies it.
@Tag("unit")
class CommandLogInstrumentGroupServiceDeleteTest {

    private static final Principal VENUE = new Principal("admin", Set.of("VENUE_OPERATOR"), "test:admin");
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    private static List<Integer> published(final AdminBroadcastChannel reader) {
        List<Integer> types = new ArrayList<>();
        while (reader.poll(record -> types.add(record.commandType() & 0xFF))) {
            // drain
        }
        return types;
    }

    @Test
    @DisplayName("refusals publish nothing, and a deletion is published and applied")
    void deleteGroup(final @TempDir Path dir) throws Exception {
        try (AdminBroadcastChannel writer = new AdminBroadcastChannel(dir.toString(), false);
             AdminBroadcastChannel reader = new AdminBroadcastChannel(dir.toString(), true)) {
            InMemoryInstrumentGroupService inner = new InMemoryInstrumentGroupService();
            CommandLogInstrumentGroupService service = new CommandLogInstrumentGroupService(inner, writer, MAPPER);
            service.createGroup(new NewGroupRequest("G1", "one", null, null, null, null, null, null), VENUE,
                    "setup").get();
            service.createGroup(new NewGroupRequest("G2", "two", null, null, null, null, null, null), VENUE,
                    "setup").get();
            inner.applyAssignment(1, null, "G2");
            assertThat(published(reader)).hasSize(2);

            assertThatThrownBy(() -> service.deleteGroup("NOPE", VENUE, "tidy").get())
                    .isInstanceOf(ExecutionException.class).hasMessageContaining("UNKNOWN_GROUP_ID: NOPE");
            assertThatThrownBy(() -> service.deleteGroup("DEFAULT", VENUE, "tidy").get())
                    .isInstanceOf(ExecutionException.class).hasMessageContaining("IMMUTABLE_GROUP");
            assertThatThrownBy(() -> service.deleteGroup("G2", VENUE, "tidy").get())
                    .isInstanceOf(ExecutionException.class)
                    .hasMessageContaining("GROUP_NOT_EMPTY: G2 has 1 assigned instrument(s)");
            assertThatThrownBy(() -> service.deleteGroup("G1", VENUE, " ").get())
                    .isInstanceOf(ExecutionException.class).hasMessageContaining("MISSING_REASON");
            assertThat(published(reader)).isEmpty();
            assertThat(inner.findGroup("G1")).isPresent();

            service.deleteGroup("G1", VENUE, "tidy").get();

            assertThat(inner.findGroup("G1")).isEmpty();
            assertThat(published(reader)).containsExactly(AdminCommandType.DELETE_INSTRUMENT_GROUP.wireValue());
        }
    }
}
