/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.RateLimitAction;
import com.soliscode.market.session.RateLimitChecker;
import com.soliscode.market.session.RateLimitSettings;
import com.soliscode.market.session.SessionRateLimitContextFactory;
import com.soliscode.market.session.SessionRateLimitOverride;

import static org.assertj.core.api.Assertions.assertThat;

/// The settings blocks' defaults: a block or setting left out takes its documented default, and one
/// given is kept (the throttle's venue defaults and per-session overrides, the SBE market-data
/// plug-in's blocks, and the Artio engine's).
@Tag("unit")
class SettingsBlockDefaultsTest {

    @Test
    @DisplayName("the throttle's venue defaults, every block left out, are the standard ones")
    void throttleDefaultsLeftOut() {
        RateLimitProperties rl = new RateLimitProperties(true, null, null, null, null);
        assertThat(rl.defaults()).isEqualTo(RateLimitSettings.Defaults.standard(true));
        assertThat(rl.extensionDefaults()).isEqualTo(SessionRateLimitContextFactory.ExtensionDefaults.STANDARD);
    }

    @Test
    @DisplayName("the throttle's venue defaults, each block given with its settings left out, are the standard ones")
    void throttleDefaultsBlocksEmpty() {
        RateLimitProperties rl = new RateLimitProperties(false,
                new RateLimitProperties.Session(null, null, null, new RateLimitProperties.Queue(null, null),
                        new RateLimitProperties.Disconnect(null, null, null),
                        new RateLimitProperties.Extension(null, null)),
                null, null, new RateLimitProperties.Otr(0, null, null));
        assertThat(rl.defaults()).isEqualTo(RateLimitSettings.Defaults.standard(false));
        assertThat(rl.extensionDefaults()).isEqualTo(SessionRateLimitContextFactory.ExtensionDefaults.STANDARD);
    }

    @Test
    @DisplayName("the throttle's venue defaults keep every setting given")
    void throttleDefaultsGiven() {
        RateLimitProperties rl = new RateLimitProperties(true,
                new RateLimitProperties.Session(7, 3, RateLimitAction.DROP, new RateLimitProperties.Queue(11, 12),
                        new RateLimitProperties.Disconnect(true, 13, 14),
                        new RateLimitProperties.Extension(true, false)),
                null, 80.0, new RateLimitProperties.Otr(30, 5.0, RateLimitChecker.OtrAction.REJECT));
        assertThat(rl.defaults()).isEqualTo(new RateLimitSettings.Defaults(true, 7, 3, RateLimitAction.DROP, 11, 12,
                true, 13, 14, 80.0, 5.0, RateLimitChecker.OtrAction.REJECT));
        assertThat(rl.extensionDefaults()).isEqualTo(new SessionRateLimitContextFactory.ExtensionDefaults(true, false));
    }

    @Test
    @DisplayName("a session's throttle override inherits every setting it leaves out")
    void sessionOverrideLeftOut() {
        assertThat(new SessionRateLimitProperties(null, null, null, null, null, null, null, null).values())
                .isEqualTo(SessionRateLimitOverride.Values.NONE);
        assertThat(new SessionRateLimitProperties(null, null, null, null, new RateLimitProperties.Queue(null, null),
                new RateLimitProperties.Disconnect(null, null, null), null,
                new RateLimitProperties.Extension(null, null)).values())
                .isEqualTo(SessionRateLimitOverride.Values.NONE);
    }

    @Test
    @DisplayName("a session's throttle override keeps every setting it gives")
    void sessionOverrideGiven() {
        SessionRateLimitProperties o = new SessionRateLimitProperties(true, 5, 6, RateLimitAction.QUEUE,
                new RateLimitProperties.Queue(7, 8), new RateLimitProperties.Disconnect(false, 9, 10), 50.0,
                new RateLimitProperties.Extension(true, false));
        assertThat(o.values()).isEqualTo(new SessionRateLimitOverride.Values(true, 5, 6, RateLimitAction.QUEUE, 7,
                8L, false, 9, 10, 50.0, true, false));
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("the SBE plug-in's blocks left out take their defaults")
    void sbeBlocksLeftOut() {
        assertThat(new MdSbeProperties.DefaultPlugin(false, null, null, null, null))
                .isEqualTo(new MdSbeProperties.DefaultPlugin(false, MdSbeProperties.DefaultPlugin.Channels.defaults(),
                        MdSbeProperties.DefaultPlugin.Encode.defaults(),
                        MdSbeProperties.DefaultPlugin.Retransmission.defaults(),
                        MdSbeProperties.DefaultPlugin.Snapshot.defaults()));
        MdSbeProperties.DefaultPlugin.Channels channels =
                new MdSbeProperties.DefaultPlugin.Channels(null, 0, null, 0, null, 0);
        assertThat(channels).isEqualTo(new MdSbeProperties.DefaultPlugin.Channels(
                "aeron:udp?endpoint=239.10.0.1:14001", 1, "", 2, "", 3));
        assertThat(new MdSbeProperties.DefaultPlugin.Channels("", 0, "", 0, "", 0).liveA())
                .isEqualTo("aeron:udp?endpoint=239.10.0.1:14001");
        assertThat(new MdSbeProperties.ControlPlane(null, null))
                .isEqualTo(new MdSbeProperties.ControlPlane("FIX", MdSbeProperties.ControlPlane.Fix.defaults()));
        assertThat(new MdSbeProperties.ControlPlane("", null).type()).isEqualTo("FIX");
    }

    @Test
    @DisplayName("the SBE plug-in's blocks keep what they are given")
    void sbeBlocksGiven() {
        MdSbeProperties.DefaultPlugin.Channels channels =
                new MdSbeProperties.DefaultPlugin.Channels("aeron:ipc", 7, "aeron:udp?endpoint=b:1", 8, "snap", 9);
        assertThat(channels.liveA()).isEqualTo("aeron:ipc");
        assertThat(channels.liveAStreamId()).isEqualTo(7);
        assertThat(channels.liveB()).isEqualTo("aeron:udp?endpoint=b:1");
        assertThat(channels.liveBStreamId()).isEqualTo(8);
        assertThat(channels.snapshot()).isEqualTo("snap");
        assertThat(channels.snapshotStreamId()).isEqualTo(9);
        MdSbeProperties.DefaultPlugin.Encode encode = new MdSbeProperties.DefaultPlugin.Encode(4096);
        MdSbeProperties.DefaultPlugin.Retransmission retransmission =
                new MdSbeProperties.DefaultPlugin.Retransmission(10, 20);
        MdSbeProperties.DefaultPlugin.Snapshot snapshot = new MdSbeProperties.DefaultPlugin.Snapshot(5, retransmission);
        MdSbeProperties.DefaultPlugin plugin =
                new MdSbeProperties.DefaultPlugin(true, channels, encode, retransmission, snapshot);
        assertThat(plugin.channels()).isSameAs(channels);
        assertThat(plugin.encode()).isSameAs(encode);
        assertThat(plugin.retransmission()).isSameAs(retransmission);
        assertThat(plugin.snapshot()).isSameAs(snapshot);
        MdSbeProperties.ControlPlane.Fix fix = new MdSbeProperties.ControlPlane.Fix(9999, 0, List.of());
        MdSbeProperties.ControlPlane plane = new MdSbeProperties.ControlPlane("NONE", fix);
        assertThat(plane.type()).isEqualTo("NONE");
        assertThat(plane.fix()).isSameAs(fix);
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("the Artio engine's settings left out or blank take their defaults, and one given is kept")
    void artioEngine() {
        assertThat(new ArtioProperties.Engine(null, null)).isEqualTo(ArtioProperties.Engine.defaults());
        assertThat(new ArtioProperties.Engine(" ", "")).isEqualTo(ArtioProperties.Engine.defaults());
        assertThat(new ArtioProperties.Engine("127.0.0.1", "aeron-archive"))
                .isEqualTo(new ArtioProperties.Engine("127.0.0.1", "aeron-archive"))
                .extracting(ArtioProperties.Engine::acceptorBindHost, ArtioProperties.Engine::messageStore)
                .containsExactly("127.0.0.1", "aeron-archive");
    }
}
