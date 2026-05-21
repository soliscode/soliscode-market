package com.soliscode.market.marketdata.spi;

/// Thrown by the MD plugin registry when boot-time plugin validation
/// fails: duplicate `(formatId, schemaVersion)` pairs (Rule PLG-3),
/// missing required channels, or unrecoverable {@link MdSbeFormatPlugin#start()}
/// failure.
///
/// Wrapping callback exceptions: NOT thrown for runtime callback
/// failures — those are caught by the dispatcher and logged per
/// Rule PLG-6.
public class MdSbePluginException extends RuntimeException {

    public MdSbePluginException(final String message) {
        super(message);
    }

    public MdSbePluginException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
