package com.soliscode.market.session.dialect;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixmd.spi.MdRequestView;

import quickfix.FieldNotFound;
import quickfix.Message;

/// QuickFIX/J-backed adapter exposing an inbound `MarketDataRequest (35=V)` to
/// plugins through the JDK-only [MdRequestView] SPI.
///
/// Bound per-call by `MarketDataAcceptor.fromApp` immediately before
/// `parseDialectMdReqExtensions` is invoked; cleared in `unbind()` after the SPI
/// call returns. Plugins MUST NOT retain a reference past the SPI call (per the
/// [MdRequestView] contract).
///
/// **Thread safety.** Bound per QuickFIX/J session thread. The adapter is intended
/// to be held in a `ThreadLocal` on the session thread so the per-thread instance
/// is reused without allocation.
public final class QfjMdRequestView implements MdRequestView {

    private static final int TAG_MDREQ_ID = 262;
    private static final int TAG_SUBSCRIPTION_REQUEST_TYPE = 263;
    private static final int TAG_MARKET_DEPTH = 264;
    private static final int TAG_MD_UPDATE_TYPE = 265;

    private @Nullable Message message;

    /// Binds the adapter to the given parsed message for the duration of one
    /// `parseDialectMdReqExtensions` call.
    ///
    /// @param messageArg the parsed inbound `35=V`
    public void bind(final Message messageArg) {
        this.message = messageArg;
    }

    /// Clears the bound reference. Called after the SPI return so the adapter
    /// does not retain the message past the call window.
    public void unbind() {
        this.message = null;
    }

    @Override
    public CharSequence mdReqId() {
        try {
            return current().getString(TAG_MDREQ_ID);
        } catch (FieldNotFound ex) {
            throw new IllegalStateException("Tag 262 MDReqID is required but absent", ex);
        }
    }

    @Override
    public char subscriptionRequestType() {
        try {
            return current().getChar(TAG_SUBSCRIPTION_REQUEST_TYPE);
        } catch (FieldNotFound ex) {
            throw new IllegalStateException("Tag 263 SubscriptionRequestType is required but absent", ex);
        }
    }

    @Override
    public int marketDepth() {
        final Message msg = current();
        if (!msg.isSetField(TAG_MARKET_DEPTH)) {
            return 0;
        }
        try {
            return msg.getInt(TAG_MARKET_DEPTH);
        } catch (FieldNotFound ex) {
            return 0;
        }
    }

    @Override
    public int mdUpdateType() {
        final Message msg = current();
        if (!msg.isSetField(TAG_MD_UPDATE_TYPE)) {
            return -1;
        }
        try {
            return msg.getInt(TAG_MD_UPDATE_TYPE);
        } catch (FieldNotFound ex) {
            return -1;
        }
    }

    @Override
    public boolean hasField(final int tag) {
        return current().isSetField(tag);
    }

    @Override
    public @Nullable CharSequence getString(final int tag) {
        final Message msg = current();
        if (!msg.isSetField(tag)) {
            return null;
        }
        try {
            return msg.getString(tag);
        } catch (FieldNotFound ex) {
            return null;
        }
    }

    @Override
    public int getInt(final int tag) {
        final Message msg = current();
        if (!msg.isSetField(tag)) {
            return Integer.MIN_VALUE;
        }
        try {
            return msg.getInt(tag);
        } catch (FieldNotFound | NumberFormatException ex) {
            return Integer.MIN_VALUE;
        }
    }

    @Override
    public char getChar(final int tag) {
        final Message msg = current();
        if (!msg.isSetField(tag)) {
            return (char) 0;
        }
        try {
            return msg.getChar(tag);
        } catch (FieldNotFound ex) {
            return (char) 0;
        }
    }

    private Message current() {
        final Message msg = message;
        if (msg == null) {
            throw new IllegalStateException("QfjMdRequestView is not bound to a message");
        }
        return msg;
    }
}
