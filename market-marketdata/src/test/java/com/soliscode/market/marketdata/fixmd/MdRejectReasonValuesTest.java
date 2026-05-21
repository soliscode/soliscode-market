package com.soliscode.market.marketdata.fixmd;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixmd.spi.MdRejectReason;
import com.soliscode.market.marketdata.fixmd.reject.MdRejectReasonValues;

import static org.assertj.core.api.Assertions.assertThat;

final class MdRejectReasonValuesTest {

    @Test
    void translatesEveryEnumValue() {
        for (final MdRejectReason r : MdRejectReason.values()) {
            assertThat(MdRejectReasonValues.toFix44(r)).isIn('0', '2', '9');
            assertThat(MdRejectReasonValues.textTokenBytes(r)).isNotEmpty();
        }
    }

    @Test
    void textTokenBytesReturnsFreshCopy() {
        final byte[] a = MdRejectReasonValues.textTokenBytes(MdRejectReason.UNAUTHORIZED);
        final byte[] b = MdRejectReasonValues.textTokenBytes(MdRejectReason.UNAUTHORIZED);
        assertThat(a).isNotSameAs(b);
        assertThat(a).containsExactly(b);
    }
}
