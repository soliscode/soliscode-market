/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.SecurityIdSource;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 041 (T-0294): `market.instruments[*].reference` binds, and is absent otherwise.
@Tag("unit")
class InstrumentReferenceBindingTest {

    /// The root under test.
    @EnableConfigurationProperties(InstrumentsProperties.class)
    static class TestConfig { }

    @Test
    @DisplayName("a treasurys reference data binds")
    void aTreasurysReferenceDataBinds() {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(TestConfig.class)
                .web(WebApplicationType.NONE)
                .run("--spring.main.banner-mode=off",
                        "--market.instruments[0].id=3", "--market.instruments[0].symbol=UST10Y",
                        "--market.instruments[0].tick=0.00390625", "--market.instruments[0].shard=0",
                        "--market.instruments[0].reference.security-type=TNOTE",
                        "--market.instruments[0].reference.security-id=91282CJL6",
                        "--market.instruments[0].reference.security-id-source=CUSIP",
                        "--market.instruments[0].reference.coupon-rate=4.5",
                        "--market.instruments[0].reference.maturity-date=2033-11-15",
                        "--market.instruments[0].reference.issue-date=2023-11-15",
                        "--market.instruments[0].reference.currency=USD",
                        "--market.instruments[1].id=1", "--market.instruments[1].symbol=AAPL",
                        "--market.instruments[1].tick=0.01", "--market.instruments[1].shard=0")) {
            var instruments = ctx.getBean(InstrumentsProperties.class).instruments();
            InstrumentReference r = instruments.get(0).referenceOrNone();
            assertThat(r.securityType()).isEqualTo("TNOTE");
            assertThat(r.securityId()).isEqualTo("91282CJL6");
            assertThat(r.securityIdSource()).isEqualTo(SecurityIdSource.CUSIP);
            assertThat(r.couponRate()).isEqualByComparingTo("4.5");
            assertThat(r.maturityDate()).isEqualTo(LocalDate.of(2033, 11, 15));
            assertThat(r.issueDate()).isEqualTo(LocalDate.of(2023, 11, 15));
            assertThat(r.currency()).isEqualTo("USD");
            assertThat(r.problems()).isEmpty();
            assertThat(instruments.get(1).reference()).isNull();
            assertThat(instruments.get(1).referenceOrNone()).isSameAs(InstrumentReference.NONE);
        }
    }
}
