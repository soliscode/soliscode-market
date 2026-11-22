/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import uk.co.real_logic.artio.session.Session;

/// T-0121 — placeholder [MdRequestReceiver] that logs every dispatch.
///
/// Used while the legacy QFJ
/// `MarketDataFIXAcceptor` still owns the
/// production MD path. Step 3 of T-0121 rewires
/// [com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge] against
/// Artio's [Session] and the bridge takes over as the production receiver;
/// this class retires at that point.
public final class LoggingMdRequestReceiver implements MdRequestReceiver {

    private static final Logger LOG = LoggerFactory.getLogger(LoggingMdRequestReceiver.class);

    /// Creates the placeholder receiver. Spring instantiates via
    /// [MdArtioLibraryConfiguration].
    public LoggingMdRequestReceiver() { }

    @Override
    public boolean onSubscribe(final Session session,
                                final byte[] symbolAscii, final int symbolLength,
                                final byte[] mdReqIdAscii, final int mdReqIdLength,
                                final boolean incremental, final int noRelatedSym) {
        LOG.info("MD subscribe (Artio, placeholder): session={} symbol={} mdReqId={} incremental={}",
                session.id(),
                new String(symbolAscii, 0, symbolLength, StandardCharsets.US_ASCII),
                new String(mdReqIdAscii, 0, mdReqIdLength, StandardCharsets.US_ASCII),
                incremental);
        return true;
    }

    @Override
    public void onUnsubscribe(final Session session,
                              final byte[] symbolAscii, final int symbolLength,
                              final byte[] mdReqIdAscii, final int mdReqIdLength) {
        LOG.info("MD unsubscribe (Artio, placeholder): session={} symbol={} mdReqId={}",
                session.id(),
                new String(symbolAscii, 0, symbolLength, StandardCharsets.US_ASCII),
                new String(mdReqIdAscii, 0, mdReqIdLength, StandardCharsets.US_ASCII));
    }

    @Override
    public void onReplayRequest(final Session session,
                                final byte[] symbolAscii, final int symbolLength,
                                final byte[] mdReqIdAscii, final int mdReqIdLength,
                                final long fromSeq, final long toSeq) {
        LOG.info("MD replay request (Artio, placeholder): session={} symbol={} range=[{}, {}]",
                session.id(),
                new String(symbolAscii, 0, symbolLength, StandardCharsets.US_ASCII),
                fromSeq, toSeq);
    }

    @Override
    public void onSessionDisconnect(final Session session) {
        LOG.info("MD session disconnect (Artio, placeholder): session={}", session.id());
    }
}
