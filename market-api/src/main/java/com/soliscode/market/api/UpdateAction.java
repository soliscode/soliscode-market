/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// The type of per-level change carried by a `BookDelta` entry.
///
/// Ordinals map directly to FIX `MDUpdateAction` (tag 279) wire values:
/// `ADD=0` (New), `MODIFY=1` (Change), `DELETE=2` (Delete).
public enum UpdateAction {

    /// A new price level has appeared in the book.
    ADD(0),

    /// The aggregate quantity at an existing price level has changed.
    MODIFY(1),

    /// A price level has been fully removed (aggregate quantity zero).
    DELETE(2);

    private final int fixWireValue;

    UpdateAction(final int fixWireValueArg) {
        this.fixWireValue = fixWireValueArg;
    }

    /// Returns the FIX `MDUpdateAction` wire value for this action.
    ///
    /// @return 0 for ADD, 1 for MODIFY, 2 for DELETE
    public int fixWireValue() {
        return fixWireValue;
    }

    /// Resolves an `UpdateAction` from its FIX `MDUpdateAction` wire value.
    ///
    /// @param wire 0, 1, or 2
    /// @return the matching `UpdateAction`
    /// @throws IllegalArgumentException if `wire` is out of range
    public static UpdateAction fromFixWireValue(final int wire) {
        return switch (wire) {
            case 0 -> ADD;
            case 1 -> MODIFY;
            case 2 -> DELETE;
            default -> throw new IllegalArgumentException(
                    "Invalid MDUpdateAction wire value: " + wire);
        };
    }
}
