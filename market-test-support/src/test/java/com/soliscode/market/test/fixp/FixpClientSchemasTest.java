/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fixp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The standard client's copy of the FIXP 1.1 session schema is the FIX Trading Community's published
/// file, unchanged (T-0434; `src/main/sbe/README.md`).
@Tag("unit")
class FixpClientSchemasTest {

    /// The SHA-256 of `v1-1/resources/SBEschemaForFIXP.xml` in FIXTradingCommunity/fixp-specification
    /// at `d0b241b438ab61189da92db3056ca56146f1c25e`.
    private static final String PUBLISHED_SHA_256 = "e14417224cbd625ca21fab118ef8ac1776a0ad7c70799950e1d3e807f4dcdac1";

    @Test
    void theSessionSchemaIsThePublishedFile() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("src/main/sbe/fixp-session.xml"));
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        assertThat(digest).isEqualTo(PUBLISHED_SHA_256);
    }
}
