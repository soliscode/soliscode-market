/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.beans.factory.DisposableBean;

import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.codecs.SourceLocation;

/// Records the primary's Aeron relay publication to the embedded Aeron Archive.
///
/// Created on the primary process (`topology-c-primary`) when
/// `market.market-data.relay-channel.aeron.archive` config is present.
/// Calls `AeronArchive.startRecording(channel, streamId, LOCAL)` so every
/// frame published on the relay publication is captured in the local archive;
/// relay late-joiners can then replay missed frames via `AeronArchiveReplay`.
public final class AeronArchiveRecorder implements DisposableBean {

    private final AeronArchive archive;
    private final long subscriptionId;

    AeronArchiveRecorder(final AeronArchive archiveArg, final String channel, final int streamId) {
        this.archive = archiveArg;
        this.subscriptionId = archiveArg.startRecording(channel, streamId, SourceLocation.LOCAL);
    }

    @Override
    public void destroy() {
        try {
            archive.stopRecording(subscriptionId);
        } finally {
            archive.close();
        }
    }
}
