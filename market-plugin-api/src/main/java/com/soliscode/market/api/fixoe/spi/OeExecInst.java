/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// An execution instruction. A dialect maps its own wire values to and from these: the same letter
/// can be another instruction in another dialect (F-040 / ADR-036, Rule DEC-2).
public enum OeExecInst {

    /// All or none.
    ALL_OR_NONE,

    /// Participate, don't initiate.
    PARTICIPATE_DONT_INITIATE,

    /// Do not increase.
    DO_NOT_INCREASE,

    /// Do not reduce.
    DO_NOT_REDUCE,

    /// Suspend.
    SUSPEND,

    /// Cancel if not best.
    CANCEL_IF_NOT_BEST,

    /// On a request: it has a value that is none of the others, or one that is malformed.
    UNKNOWN
}
