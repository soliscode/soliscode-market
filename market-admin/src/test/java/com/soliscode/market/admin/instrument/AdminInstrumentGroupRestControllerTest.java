/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.instrument;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.InstrumentGroupService;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminInstrumentGroupRestControllerTest {

    private final InstrumentGroupService service = Mockito.mock(InstrumentGroupService.class);
    private final AdminInstrumentGroupRestController controller = new AdminInstrumentGroupRestController(service);

    @Test
    @DisplayName("list groups returns all groups ordered by id")
    void listGroupsReturnsAllGroupsOrderedById() {
        InstrumentGroup beta = group("beta");
        InstrumentGroup alpha = group("alpha");
        Mockito.when(service.allGroups()).thenReturn(List.of(beta, alpha));

        ResponseEntity<?> response = controller.listGroups();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(((Map<?, ?>) response.getBody()).get("groups")).isEqualTo(List.of(alpha, beta));
    }

    @Test
    @DisplayName("get group returns the group or 404")
    void getGroupReturnsTheGroupOr404() {
        InstrumentGroup alpha = group("alpha");
        Mockito.when(service.findGroup("alpha")).thenReturn(Optional.of(alpha));
        Mockito.when(service.findGroup("missing")).thenReturn(Optional.empty());

        ResponseEntity<?> found = controller.getGroup("alpha");
        assertThat(found.getStatusCode().value()).isEqualTo(200);
        assertThat(((Map<?, ?>) found.getBody()).get("group")).isEqualTo(alpha);

        ResponseEntity<?> missing = controller.getGroup("missing");
        assertThat(missing.getStatusCode().value()).isEqualTo(404);
        assertThat(((Map<?, ?>) missing.getBody()).get("code")).isEqualTo("NOT_FOUND");
    }

    private static InstrumentGroup group(final String id) {
        return new InstrumentGroup(id, id.toUpperCase(), null, null, null, null, null, Set.of(), null, null, 1L, 1L);
    }
}
