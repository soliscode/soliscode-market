package com.soliscode.market.session.fixoe;

import com.soliscode.market.api.fixoe.spi.OeMassCancelView;

/// Reusable, mutable [OeMassCancelView] the plugin populates while decoding an
/// `OrderMassCancelRequest (35=q)` (F-040 / ADR-036). Single-threaded use on the
/// inbound poll thread; valid only for the duration of the
/// [com.soliscode.market.api.fixoe.spi.OeRequestSink#onMassCancel] callback.
public final class MutableOeMassCancelView implements OeMassCancelView {

    private CharSequence clOrdId = "";
    private char massCancelRequestType;
    private boolean hasSymbol;
    private CharSequence symbol = "";

    /// Populates the view from a decoded mass-cancel request.
    ///
    /// @param clOrdIdArg     the `ClOrdID (11)`
    /// @param typeArg        the `MassCancelRequestType (530)`
    /// @param hasSymbolArg   whether a `Symbol (55)` was present
    /// @param symbolArg      the `Symbol (55)` (empty if session-scoped)
    public void set(final CharSequence clOrdIdArg, final char typeArg,
                    final boolean hasSymbolArg, final CharSequence symbolArg) {
        this.clOrdId = clOrdIdArg;
        this.massCancelRequestType = typeArg;
        this.hasSymbol = hasSymbolArg;
        this.symbol = symbolArg;
    }

    @Override public CharSequence clOrdId() { return clOrdId; }

    @Override public char massCancelRequestType() { return massCancelRequestType; }

    @Override public boolean hasSymbol() { return hasSymbol; }

    @Override public CharSequence symbol() { return symbol; }
}
