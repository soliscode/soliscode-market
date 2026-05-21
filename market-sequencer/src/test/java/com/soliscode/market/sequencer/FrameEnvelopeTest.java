package com.soliscode.market.sequencer;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminResponse;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class FrameEnvelopeTest {

    private static AdminCommand stubCommand(final int type) {
        return new AdminCommand() {
            @Override public int commandType() { return type; }
            @Override public int sessionId()   { return 0; }
            @Override public int instrumentId(){ return -1; }
            @Override public int firmId()      { return 0; }
            @Override public int accountId()   { return 0; }
            @Override public long parameter()  { return 0L; }
            @Override public long correlationId() { return 1L; }
        };
    }

    @Test
    void matchingCommand_factory_setsCorrectFrameType() {
        ByteBuffer buf = ByteBuffer.wrap(new byte[]{1, 2, 3});
        FrameEnvelope env = FrameEnvelope.matchingCommand(buf);

        assertThat(env.frameType()).isEqualTo(FrameEnvelope.FRAME_TYPE_MATCHING_COMMAND);
        assertThat(env.payload()).isSameAs(buf);
        assertThat(env.adminCommand()).isNull();
        assertThat(env.responseCallback()).isNull();
    }

    @Test
    void adminCommand_factory_setsCorrectFrameType_andFields() {
        ByteBuffer buf = ByteBuffer.wrap(new byte[]{4, 5, 6});
        AdminCommand cmd = stubCommand(1);
        List<AdminResponse> responses = new ArrayList<>();

        FrameEnvelope env = FrameEnvelope.adminCommand(buf, cmd, responses::add);

        assertThat(env.frameType()).isEqualTo(FrameEnvelope.FRAME_TYPE_ADMIN_COMMAND);
        assertThat(env.payload()).isSameAs(buf);
        assertThat(env.adminCommand()).isSameAs(cmd);
        assertThat(env.responseCallback()).isNotNull();
    }

    @Test
    void frameTypeConstants_haveDistinctValues() {
        assertThat(FrameEnvelope.FRAME_TYPE_MATCHING_COMMAND)
                .isNotEqualTo(FrameEnvelope.FRAME_TYPE_ADMIN_COMMAND);
    }

    @Test
    void recordEquality_andHashCode() {
        ByteBuffer buf = ByteBuffer.allocate(4);
        FrameEnvelope a = new FrameEnvelope(
                FrameEnvelope.FRAME_TYPE_MATCHING_COMMAND, buf, null, null);
        FrameEnvelope b = new FrameEnvelope(
                FrameEnvelope.FRAME_TYPE_MATCHING_COMMAND, buf, null, null);
        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
    }
}
