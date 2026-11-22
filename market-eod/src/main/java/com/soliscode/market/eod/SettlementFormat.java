/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;

/// Pluggable interface for writing settlement records to an output stream.
///
/// Decouples position computation from wire format. Does not control
/// file naming or directory structure.
///
/// Thread safety: implementations must be safe for single-threaded use by EodProcessor.
public interface SettlementFormat {

    /// Returns the file extension for this format (e.g. "csv").
    ///
    /// @return the file extension without a leading dot
    String fileExtension();

    /// Writes all records to the given output stream.
    ///
    /// @param records the settlement records to write
    /// @param out the output stream to write to
    /// @throws IOException if an I/O error occurs during writing
    void write(List<SettlementRecord> records, OutputStream out) throws IOException;
}
