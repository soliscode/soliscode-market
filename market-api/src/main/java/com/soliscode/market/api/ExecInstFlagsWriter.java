/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Mix-in interface implemented by mutable [MatchingCommand]
/// implementations that allow late-stage stamping of the
/// `execInstFlags` field (T-0044). Lets `FIXTranslator` set the
/// parsed `ExecInst` bitmask on a freshly-built command without
/// widening the {@code com.soliscode.market.session.FIXTranslator.MatchingCommandFactory}
/// interface (which is implemented by ~10 test stubs).
///
/// Same pattern as [ParticipantIdWriter] (T-0062 / ADR 023).
public interface ExecInstFlagsWriter {

    /// Sets the ExecInst bitmask on this command. Bit positions per
    /// [com.soliscode.market.api.features.ExecInstFlags]:
    /// AON=0, PDI=1, DNI=2, DNR=3, SUSPEND=4, CINB=5.
    ///
    /// @param execInstFlags the parsed ExecInst bitmask (`0` = no flags)
    void setExecInstFlags(int execInstFlags);
}
