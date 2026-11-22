/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.fix;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.soliscode.market.admin.AdminProperties;

/// Validates FIX Logon requests against the authorized CompID list.
///
/// Rejects sessions not in the authorized list (market.admin.fix.authorized-comp-ids).
///
/// Thread safety: shared-read — the authorized set is immutable after construction.
public class AdminCompIdValidator {

    /// Pre-built lookup set from config at construction time; immutable thereafter
    /// HashSet<String> with combined key "senderCompId:targetCompId"
    private final Set<String> authorizedPairs;

    /// Creates the validator from the configured list of authorized CompID pairs.
    ///
    /// @param authorizedCompIds the authorized sender/target CompID pairs
    public AdminCompIdValidator(final List<AdminProperties.AuthorizedCompId> authorizedCompIds) {
        this.authorizedPairs = new HashSet<>(authorizedCompIds.size() * 2);
        for (final AdminProperties.AuthorizedCompId pair : authorizedCompIds) {
            authorizedPairs.add(pair.senderCompId() + ":" + pair.targetCompId());
        }
    }

    /// Returns true if the given SenderCompID + TargetCompID pair is authorized.
    ///
    /// @param senderCompId the CompID from the inbound Logon (client)
    /// @param targetCompId the CompID from the inbound Logon (server / acceptor side)
    ///
    /// @return true if the session is authorized to send admin commands
    public boolean isAuthorized(final String senderCompId, final String targetCompId) {
        return authorizedPairs.contains(senderCompId + ":" + targetCompId);
    }
}
