/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import java.util.Objects;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.builder.SessionHeaderEncoder;
import uk.co.real_logic.artio.decoder.SessionHeaderDecoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.SessionIdStrategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/// T-0182 (Feature 040 §6.2): the session key by version, on its own (a real engine's tests are
/// `market-app`'s).
@Tag("unit")
class VersionedSessionIdStrategyTest {

    private final VersionedSessionIdStrategy strategy = new VersionedSessionIdStrategy();
    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[256]);

    @Test
    @DisplayName("a participant has a different key for each version, the same each time, from its BeginString")
    void aParticipantHasADifferentKeyForEachVersion() {
        CompositeKey fix44 = strategy.onAcceptLogon(header("FIX.4.4", "CLIENT", "VENUE"));
        CompositeKey fixt = strategy.onAcceptLogon(header("FIXT.1.1", "CLIENT", "VENUE"));

        assertThat(fix44).isEqualTo(strategy.onAcceptLogon(header("FIX.4.4", "CLIENT", "VENUE")))
                .hasSameHashCodeAs(strategy.onAcceptLogon(header("FIX.4.4", "CLIENT", "VENUE")))
                .isNotEqualTo(fixt)
                .isNotEqualTo(strategy.onAcceptLogon(header("FIX.4.4", "CLIENT2", "VENUE")))
                .isNotEqualTo(strategy.onAcceptLogon(header("FIX.4.4", "CLIENT", "VENUE2")));
        assertThat(fixt.localCompId()).isEqualTo("VENUE");
        assertThat(fixt.remoteCompId()).isEqualTo("CLIENT");
        assertThat(fixt.localLocationId()).isEqualTo("FIXT.1.1");
        assertThat(fixt.localSubId() + fixt.remoteSubId() + fixt.remoteLocationId()).isEmpty();
        assertThat(fixt).hasToString("FIXT.1.1:VENUE->CLIENT");
    }

    @Test
    @DisplayName("a Logon's location and sub ids choose nothing")
    void aLogonsLocationAndSubIdsChooseNothing() {
        SessionHeaderDecoder header = header("FIX.4.4", "CLIENT", "VENUE");
        char[] other = "FIXT.1.1".toCharArray();
        when(header.targetLocationID()).thenReturn(other);
        when(header.targetLocationIDLength()).thenReturn(other.length);
        when(header.senderLocationID()).thenReturn(other);
        when(header.senderLocationIDLength()).thenReturn(other.length);
        when(header.targetSubID()).thenReturn(other);
        when(header.targetSubIDLength()).thenReturn(other.length);
        when(header.senderSubID()).thenReturn(other);
        when(header.senderSubIDLength()).thenReturn(other.length);
        assertThat(strategy.onAcceptLogon(header))
                .isEqualTo(strategy.onAcceptLogon(header("FIX.4.4", "CLIENT", "VENUE")));
    }

    @Test
    @DisplayName("a Logon with no CompID or BeginString is refused")
    void aLogonWithNoCompIdOrBeginStringIsRefused() {
        for (final SessionHeaderDecoder header : new SessionHeaderDecoder[] {header("FIX.4.4", "", "VENUE"),
            header("FIX.4.4", "CLIENT", ""), header("", "CLIENT", "VENUE")}) {
            assertThatThrownBy(() -> strategy.onAcceptLogon(header)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("a lookup finds its version's key, and one with no version finds none and does not throw")
    void aLookupFindsItsVersionsKey() {
        CompositeKey fixt = strategy.onAcceptLogon(header("FIXT.1.1", "CLIENT", "VENUE"));
        assertThat(lookup("FIXT.1.1")).isEqualTo(fixt);
        assertThat(lookup("FIX.4.4")).isNotEqualTo(fixt);
        assertThat(lookup(null)).isNotEqualTo(fixt).isNotEqualTo(lookup("FIX.4.4"));
    }

    @Test
    @DisplayName("only the CompIDs are sent")
    void onlyTheCompIdsAreSent() {
        SessionHeaderEncoder header = mock(SessionHeaderEncoder.class);
        strategy.setupSession(lookup("FIXT.1.1"), header);
        verify(header).senderCompID("VENUE");
        verify(header).targetCompID("CLIENT");
        verifyNoMoreInteractions(header);
    }

    @Test
    @DisplayName("a saved key is read back, whatever is in its CompIDs, and takes only the space it says")
    void aSavedKeyIsReadBack() {
        for (final String compId : new String[] {"C", "A\nB", "A\u0000B", "x".repeat(100)}) {
            CompositeKey key = strategy.onAcceptLogon(header("FIXT.1.1", compId, "VENUE"));
            int length = strategy.save(key, buffer, 7);
            assertThat(length).isEqualTo(1 + 3 * 2 + "VENUE".length() + compId.length() + "FIXT.1.1".length());
            assertThat(strategy.load(buffer, 7, length)).isEqualTo(key);

            UnsafeBuffer exact = new UnsafeBuffer(new byte[7 + length]);
            assertThat(strategy.save(key, exact, 7)).isEqualTo(length);
            UnsafeBuffer small = new UnsafeBuffer(new byte[7 + length - 1]);
            assertThat(strategy.save(key, small, 7)).isEqualTo(SessionIdStrategy.INSUFFICIENT_SPACE);
            assertThat(small.byteArray()).as("nothing is written").containsOnly(0);
        }
        CompositeKey large = strategy.onInitiateLogon("V", null, "FIX.4.4", "x".repeat(40_000), null, null);
        assertThat(strategy.save(large, new UnsafeBuffer(new byte[80_000]), 0))
                .isEqualTo(SessionIdStrategy.INSUFFICIENT_SPACE);
    }

    @Test
    @DisplayName("a key cut short, with more after it, with no version or of another format is not read")
    void aKeyThatIsNotWholeIsNotRead() {
        int length = strategy.save(lookup("FIXT.1.1"), buffer, 0);
        for (int cut = 0; cut < length; cut++) {
            assertThat(strategy.load(buffer, 0, cut)).as("%d of %d bytes", cut, length).isNull();
        }
        assertThat(strategy.load(buffer, 0, length + 1)).as("one byte more").isNull();
        assertThat(strategy.load(buffer, 0, strategy.save(lookup(null), buffer, 0))).as("no version").isNull();

        strategy.save(lookup("FIXT.1.1"), buffer, 0);
        buffer.putShort(1, (short) -1);
        assertThat(strategy.load(buffer, 0, length)).as("a negative length").isNull();
        strategy.save(lookup("FIXT.1.1"), buffer, 0);
        buffer.putByte(0, (byte) 1);
        assertThat(strategy.load(buffer, 0, length)).as("another format").isNull();

        SessionIdStrategy artio = SessionIdStrategy.senderAndTarget();
        CompositeKey old = artio.onInitiateLogon("VENUE", null, null, "CLIENT", null, null);
        assertThat(strategy.load(buffer, 0, artio.save(old, buffer, 0))).as("Artio's own key").isNull();
    }

    @Test
    @DisplayName("each message's CompIDs must be the session's, whole, and the version is not compared")
    void eachMessagesCompIdsMustBeTheSessions() {
        CompositeKey key = lookup("FIXT.1.1");
        assertThat(strategy.validateCompIds(key, header("FIXT.1.1", "CLIENT", "VENUE"))).isZero();
        assertThat(strategy.validateCompIds(key, header("", "CLIENT", "VENUE"))).isZero();
        for (final String wrong : new String[] {"CLIENX", "CLIEN", "CLIENT2", ""}) {
            assertThat(strategy.validateCompIds(key, header("FIXT.1.1", wrong, "VENUE"))).as(wrong).isEqualTo(49);
        }
        for (final String wrong : new String[] {"VENUX", "VENU", "VENUE2", ""}) {
            assertThat(strategy.validateCompIds(key, header("FIXT.1.1", "CLIENT", wrong))).as(wrong).isEqualTo(56);
        }
    }

    @Test
    @DisplayName("a decoder's leftover characters after a CompID's length are not read")
    void aDecodersLeftoverCharactersAreNotRead() {
        SessionHeaderDecoder header = header("FIXT.1.1", "CLIENT", "VENUE");
        when(header.senderCompID()).thenReturn("CLIENTOLD".toCharArray());
        when(header.beginString()).thenReturn("FIXT.1.1OLD".toCharArray());
        assertThat(strategy.onAcceptLogon(header)).isEqualTo(lookup("FIXT.1.1"));
        assertThat(strategy.validateCompIds(lookup("FIXT.1.1"), header)).isZero();
    }

    private CompositeKey lookup(final @Nullable String version) {
        return Objects.requireNonNull(strategy.onInitiateLogon("VENUE", null, version, "CLIENT", null, null));
    }

    private static SessionHeaderDecoder header(final String beginString, final String sender, final String target) {
        SessionHeaderDecoder header = mock(SessionHeaderDecoder.class);
        when(header.beginString()).thenReturn(beginString.toCharArray());
        when(header.beginStringLength()).thenReturn(beginString.length());
        when(header.senderCompID()).thenReturn(sender.toCharArray());
        when(header.senderCompIDLength()).thenReturn(sender.length());
        when(header.targetCompID()).thenReturn(target.toCharArray());
        when(header.targetCompIDLength()).thenReturn(target.length());
        return header;
    }
}
