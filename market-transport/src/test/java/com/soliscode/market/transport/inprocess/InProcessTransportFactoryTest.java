package com.soliscode.market.transport.inprocess;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class InProcessTransportFactoryTest {

    @Test
    void should_createMpscTransport_when_createMpscCalled() {
        InProcessTransportFactory factory = new InProcessTransportFactory(64);
        InProcessTransport<?, ?> t = factory.createMpsc();
        assertThat(t).isNotNull();
        t.close();
    }

    @Test
    void should_createSpscTransport_when_createSpscCalled() {
        InProcessTransportFactory factory = new InProcessTransportFactory(64);
        InProcessTransport<?, ?> t = factory.createSpsc();
        assertThat(t).isNotNull();
        t.close();
    }

    @Test
    void should_throwException_when_capacityNotPowerOfTwo() {
        assertThatThrownBy(() -> new InProcessTransportFactory(100))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void should_acceptAllPowerOfTwoCapacities() {
        for (int cap = 1; cap <= 65536; cap *= 2) {
            final int c = cap;
            assertThatNoException().isThrownBy(() -> {
                InProcessTransportFactory f = new InProcessTransportFactory(c);
                assertThat(f.queueCapacity()).isEqualTo(c);
            });
        }
    }

    @Test
    void should_useConfiguredCapacity_when_creating() {
        InProcessTransportFactory factory = new InProcessTransportFactory(4);
        InProcessTransport<MutableMatchingCommand, MutableMatchingEvent> t = factory.createSpsc();
        try {
            MutableMatchingCommand cmd = new MutableMatchingCommand().commandType(1).orderId(1L);
            // Fill 4 slots
            for (int i = 0; i < 4; i++) {
                assertThat(t.send(new MutableMatchingCommand().commandType(1).orderId(i))).isTrue();
            }
            // 5th should fail
            assertThat(t.send(cmd)).isFalse();
        } finally {
            t.close();
        }
    }
}
