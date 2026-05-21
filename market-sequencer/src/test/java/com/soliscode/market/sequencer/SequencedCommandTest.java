package com.soliscode.market.sequencer;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SequencedCommandTest {

    @Test
    void accessors_returnConstructorValues() {
        UnsafeBuffer buf = new UnsafeBuffer(new byte[]{10, 20, 30});
        SequencedCommand cmd = new SequencedCommand(42L, buf, 3);

        assertThat(cmd.seqNo()).isEqualTo(42L);
        assertThat(cmd.payload()).isSameAs(buf);
        assertThat(cmd.payloadLength()).isEqualTo(3);
    }

    @Test
    void recordEquality_basedOnFields() {
        UnsafeBuffer buf = new UnsafeBuffer(new byte[4]);
        SequencedCommand a = new SequencedCommand(1L, buf, 4);
        SequencedCommand b = new SequencedCommand(1L, buf, 4);
        assertThat(a).isEqualTo(b);
    }

    @Test
    void toString_includesSeqNo() {
        UnsafeBuffer buf = new UnsafeBuffer(new byte[2]);
        SequencedCommand cmd = new SequencedCommand(99L, buf, 2);
        assertThat(cmd.toString()).contains("99");
    }
}
