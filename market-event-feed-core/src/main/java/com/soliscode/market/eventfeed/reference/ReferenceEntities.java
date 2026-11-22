/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.reference;

import java.util.List;

/// Entity names of the reference-data state tables (ADR-037 §3, T-0189) and their key columns.
public final class ReferenceEntities {

    /// Instruments, keyed by instrument id (key column `id`).
    public static final String INSTRUMENTS = "instruments";
    /// Instrument groups, keyed by group id (key column `groupId`).
    public static final String INSTRUMENT_GROUPS = "instrument-groups";
    /// Firms, keyed by firm id (key column `id`).
    public static final String FIRMS = "firms";
    /// Accounts, keyed by account id (key column `id`). Closed accounts stay, with `closed = true`.
    public static final String ACCOUNTS = "accounts";
    /// FIX sessions, keyed `<senderCompId>/<targetCompId>` (key column `sessionKey`). Removed
    /// sessions stay, with `removed = true`.
    public static final String SESSIONS = "sessions";
    /// Runtime configuration, keyed by config key name (key column `name`).
    public static final String CONFIG = "config";

    /// Every reference-data entity, in resync order.
    public static final List<String> ALL = List.of(INSTRUMENTS, INSTRUMENT_GROUPS, FIRMS, ACCOUNTS, SESSIONS, CONFIG);

    /// Synthetic key column of the `sessions` table.
    public static final String SESSION_KEY_COLUMN = "sessionKey";

    private ReferenceEntities() {
    }
}
