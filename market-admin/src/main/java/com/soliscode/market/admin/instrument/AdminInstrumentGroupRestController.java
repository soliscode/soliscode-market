/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.instrument;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.InstrumentGroupService;

/// Read-only typed admin REST endpoints for instrument groups (ADR-016; T-0189).
///
/// Instrument groups previously had no REST surface. These GETs let the market event feed rebuild
/// YAML-seeded groups on a cold start (ADR-037 §4) — the admin broadcast only carries mutations
/// made after startup. Group mutations stay on their existing paths.
///
/// Endpoints:
/// - `GET /admin/instrument-groups` → `{"groups": [...]}`, ordered by `groupId`
/// - `GET /admin/instrument-groups/{groupId}` → `{"group": {...}}`, or 404
@RestController
@RequestMapping("/admin")
public class AdminInstrumentGroupRestController {

    private final InstrumentGroupService groupService;

    /// Creates the controller.
    ///
    /// @param groupServiceArg the instrument-group service
    public AdminInstrumentGroupRestController(final InstrumentGroupService groupServiceArg) {
        this.groupService = groupServiceArg;
    }

    /// Returns all instrument groups, ordered by group id.
    ///
    /// @return 200 with `{"groups": [...]}`
    @GetMapping(value = "/instrument-groups", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listGroups() {
        List<InstrumentGroup> groups = groupService.allGroups().stream()
                .sorted(Comparator.comparing(InstrumentGroup::groupId))
                .toList();
        return ResponseEntity.ok(Map.of("groups", groups));
    }

    /// Returns one instrument group.
    ///
    /// @param groupId the group id
    /// @return 200 with `{"group": {...}}`, or 404 if unknown
    @GetMapping(value = "/instrument-groups/{groupId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getGroup(final @PathVariable("groupId") String groupId) {
        return groupService.findGroup(groupId)
                .<ResponseEntity<?>>map(group -> ResponseEntity.ok(Map.of("group", group)))
                .orElseGet(() -> ResponseEntity.status(404).body(
                        Map.of("code", "NOT_FOUND", "reason", "unknown instrument group " + groupId)));
    }
}
