/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// An order's time in force. A dialect maps its own wire values to and from these (F-040 /
/// ADR-036, Rule DEC-2).
public enum OeTimeInForce {

    /// Day.
    DAY,

    /// Good till cancel.
    GTC,

    /// At the opening.
    AT_THE_OPENING,

    /// Immediate or cancel.
    IOC,

    /// Fill or kill.
    FOK,

    /// At the close.
    AT_THE_CLOSE,

    /// Good till date.
    GTD,

    /// Absent, or a value that is none of the others.
    UNKNOWN
}
