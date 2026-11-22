/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Objects;

/// A trading firm registered with the exchange.
///
/// Firms are the top-level entities under `MembershipService`. Sessions and
/// accounts belong to a firm; firm-level suspension cascades to every
/// session and account for that firm. Firm-level risk limits apply
/// to all accounts aggregated under the firm.
///
/// Ingress-validated and runtime-mutable via `MembershipService.createFirm`
/// / `updateFirm` / `suspendFirm` / `resumeFirm`.
///
/// **Field semantics:**
/// - `id` — stable integer identity; never reused after close.
/// - `name` — human-readable firm name for logs and admin UI.
/// - `smpEnabled` — firm-level self-match prevention flag.
/// - `suspended` — if true, `PreTradeValidator` rejects inbound orders for
///   every session mapped to this firmId with reason "Firm suspended".
/// - `createdAtNanos` — wall-clock nanos when `CREATE_FIRM` committed to
///   the broadcast log. 0 for YAML-seeded firms.
/// - `updatedAtNanos` — wall-clock nanos of the most recent mutation
///   (including suspend/resume).
///
/// @param id stable firm identifier
/// @param name human-readable firm name
/// @param smpEnabled firm-level self-match prevention flag
/// @param suspended true if the firm is currently suspended
/// @param createdAtNanos wall-clock nanos of creation (0 for YAML seed)
/// @param updatedAtNanos wall-clock nanos of the most recent mutation
public record Firm(
        int id,
        String name,
        boolean smpEnabled,
        boolean suspended,
        long createdAtNanos,
        long updatedAtNanos
) {

    /// Compact constructor validating identity and name.
    public Firm {
        if (id <= 0) {
            throw new IllegalArgumentException("firm id must be positive: " + id);
        }
        Objects.requireNonNull(name, "firm name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("firm name must not be blank");
        }
    }

    /// Returns a copy of this firm with `suspended` flipped to true and
    /// `updatedAtNanos` set to the given timestamp.
    ///
    /// @param timestampNanos wall-clock nanos of the suspension event
    /// @return suspended copy
    public Firm withSuspended(final long timestampNanos) {
        return new Firm(id, name, smpEnabled, true, createdAtNanos, timestampNanos);
    }

    /// Returns a copy of this firm with `suspended` set to false and
    /// `updatedAtNanos` set to the given timestamp.
    ///
    /// @param timestampNanos wall-clock nanos of the resume event
    /// @return resumed copy
    public Firm withResumed(final long timestampNanos) {
        return new Firm(id, name, smpEnabled, false, createdAtNanos, timestampNanos);
    }
}
