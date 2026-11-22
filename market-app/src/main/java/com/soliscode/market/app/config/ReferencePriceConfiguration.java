/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Objects;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.session.FileReferencePriceStore;
import com.soliscode.market.session.JdbcReferencePriceStore;
import com.soliscode.market.session.LastTradePriceCache;
import com.soliscode.market.session.ReferencePriceStore;

/// Wires the `ReferencePriceStore` implementation selected by
/// `market.session.reference-price.store-type`.
///
/// Implementations:
///
///   - `NONE` — no-op store; `LastTradePriceCache` starts empty
///   - `FILE` — `FileReferencePriceStore`
///   - `JDBC` — `JdbcReferencePriceStore`
@Configuration
public class ReferencePriceConfiguration {

    /// Creates reference price configuration.
    public ReferencePriceConfiguration() {}

    /// Creates the reference price store based on configured store type.
    ///
    /// @param sessionStore session-store properties
    /// @param dataSource application data source (optional)
    /// @return reference price store
    @Bean
    public ReferencePriceStore referencePriceStore(
            final SessionStoreProperties sessionStore,
            final @Autowired(required = false) DataSource dataSource) {

        if (sessionStore.referencePrice() == null) {
            return noOpStore();
        }

        SessionStoreProperties.ReferencePrice rp = sessionStore.referencePrice();
        return switch (rp.storeType()) {
            case NONE -> noOpStore();
            case FILE -> new FileReferencePriceStore(
                    Objects.requireNonNull(rp.filePath()));
            case JDBC -> {
                if (dataSource == null) {
                    throw new IllegalStateException(
                            "DataSource required for reference-price.store-type=JDBC");
                }
                yield new JdbcReferencePriceStore(dataSource);
            }
        };
    }

    private static ReferencePriceStore noOpStore() {
        return new ReferencePriceStore() {
            @Override
            public void loadInto(final LastTradePriceCache cache) {
                // no-op
            }

            @Override
            public void persist(final LastTradePriceCache cache) {
                // no-op
            }
        };
    }
}
