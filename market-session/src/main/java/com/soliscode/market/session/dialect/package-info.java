/// Per-session dialect resolution for the F-038 FIX market-data plugin subsystem.
///
/// Holds the SenderCompID → `formatId` mapping table and the Logon-time validation
/// path that issues `Logout (35=5)` for any of the four DIA-* failure modes
/// (INVALID_DIALECT_CONFIG, DIALECT_NOT_LOADED, BEGINSTRING_MISMATCH,
/// APPLVERID_MISMATCH). Also exposes the `QfjMdRequestView` adapter that wraps an
/// inbound `quickfix.Message` so plugins can read both standard and dialect tags
/// through the JDK-only [com.soliscode.market.api.fixmd.spi.MdRequestView] SPI.
@NullMarked
package com.soliscode.market.session.dialect;

import org.jspecify.annotations.NullMarked;
