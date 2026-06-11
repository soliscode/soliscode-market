package com.soliscode.market.session.fixoe;

import com.soliscode.market.api.fixoe.spi.OeCancelView;

/// Reusable, mutable [OeCancelView] the plugin populates while decoding an
/// `OrderCancelRequest (35=F)` (F-040 / ADR-036). Single-threaded use on the
/// inbound poll thread; valid only for the duration of the
/// [com.soliscode.market.api.fixoe.spi.OeRequestSink#onCancel] callback.
public final class MutableOeCancelView implements OeCancelView {

    private CharSequence clOrdId = "";
    private CharSequence origClOrdId = "";
    private CharSequence symbol = "";

    /// Populates the view from a decoded cancel request.
    ///
    /// @param clOrdIdArg     the `ClOrdID (11)`
    /// @param origClOrdIdArg the `OrigClOrdID (41)`
    /// @param symbolArg      the `Symbol (55)`
    public void set(final CharSequence clOrdIdArg, final CharSequence origClOrdIdArg,
                    final CharSequence symbolArg) {
        this.clOrdId = clOrdIdArg;
        this.origClOrdId = origClOrdIdArg;
        this.symbol = symbolArg;
    }

    @Override public CharSequence clOrdId() { return clOrdId; }

    @Override public CharSequence origClOrdId() { return origClOrdId; }

    @Override public CharSequence symbol() { return symbol; }
}
