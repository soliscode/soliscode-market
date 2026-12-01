/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/// T-0182: what the venue does with FIX 4.4 order-entry input, message by message, as it did before
/// plugin API 2.0.0 gave the codes types of their own.
///
/// Each case is a raw FIX 4.4 message. Its outcome is what the translator made of it: the command's
/// arguments, the order's context and every reject with its code and text. None of these is a type
/// of the plugin API, so the recording (`fix44-oe-input.txt.gz`) was made by the code from before the
/// change and is compared with the code after it. **Never record it again to make this test pass.**
/// `gunzip -c` shows it, and a run writes its own to `target/`, to compare.
///
/// T-0487 changed some mass cancels, by the user's decisions. The recording is as it was, and
/// `fix44-oe-input-T-0487.txt` has each of those, with its new outcome and the reason. Nothing but a
/// mass cancel can be in it.
///
/// The decoder of every message but a mass cancel is an on-the-fly tag walk, and a field it cannot
/// read can end the walk, so the fields after it are lost (#446, kept as it is). So each value is sent
/// with its field first, before every field that matters, and last, after them.
@Tag("unit")
class Fix44OeInputParityTest {

    /// Leading zeros, several digits, signs, letters, spaces, decimals, too many digits, and empty.
    private static final List<String> VALUES = List.of("", "0", "1", "2", "3", "4", "5", "6", "7", "8", "9",
            "00", "01", "02", "007", "10", "12", "54", "77", "+1", "-1", "-", " ", " 1", "1 ", "1 2", "1.0",
            "A", "C", "H", "M", "P", "Z", "a", "d", "1A", "A1", "?", "2147483647", "2147483648", "99999999999");
    private static final List<String> EXEC_INSTS = List.of("", " ", "G", "6", "E", "F", "S", "Z", "d", "M", "P",
            "R", "L", "g", "G 6", "G  6", " G", "G ", "G6", "6 E F", "E E", "G Z", "S d");
    private static final List<String> ORD_TYPES = List.of("", "1", "2", "3", "4", "5", "01", "M", "C", "P", "?");
    private static final List<String> TIFS = List.of("", "0", "1", "2", "3", "4", "5", "6", "7", "8", "02", "A");
    private static final List<Integer> NUMERIC_TAGS = List.of(21, 40, 54, 59, 1094);

    private static final String ORDER = "11=C-1|21=1|55=AAPL|54=1|38=100|40=2|44=100|59=0|1=ACCT1|";
    private static final String REPLACE = "11=R-1|41=O-1|21=1|55=AAPL|54=1|38=120|40=2|44=101|59=0|1=ACCT1|";

    @Test
    @DisplayName("FIX 4.4 input has the outcome it had before plugin API 2.0.0, but for T-0487's mass cancels")
    void fix44InputHasTheOutcomeItHadBeforePluginApi200() throws IOException {
        List<String> actual = new ArrayList<>();
        for (final boolean everyFeature : new boolean[] {false, true}) {
            orders(actual, everyFeature);
            replaces(actual, everyFeature, "1");
            replaces(actual, everyFeature, "2");
        }
        execInstReplaces(actual);
        massCancels(actual);
        OeInputVenue.compareWithRecording("fix44-oe-input", "/fix44-oe-input-T-0487.txt", actual);
    }

    // ------------------------------------------------------------------ cases

    private static void orders(final List<String> out, final boolean everyFeature) {
        for (final String body : variants(ORDER)) {
            out.add(new OeInputVenue(everyFeature, ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL).order(body));
        }
        // Coherence, auction types, prices and stops: every order type with every time in force.
        for (final String ordType : ORD_TYPES) {
            for (final String tif : TIFS) {
                for (final String prices : List.of("", "44=100|", "99=99|", "44=100|99=99|")) {
                    String body = "11=C-1|55=AAPL|54=2|38=100|40=" + ordType + "|59=" + tif + "|" + prices
                            + "432=20991231|";
                    out.add(new OeInputVenue(everyFeature, ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL)
                            .order(body));
                }
            }
        }
    }

    private static void replaces(final List<String> out, final boolean everyFeature, final String side) {
        String base = REPLACE.replace("|54=1|", "|54=" + side + "|");
        for (final String body : variants(base)) {
            OeInputVenue venue = new OeInputVenue(everyFeature, ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL);
            out.add(venue.replace(side, "40=2|44=100|59=0|", body));
        }
        // What a missing OrdType or TimeInForce is taken from: the order's own.
        for (final String original : List.of("40=1|59=0|", "40=2|44=100|59=1|", "40=2|44=100|59=6|432=20991231|",
                "40=3|99=99|59=0|", "40=4|44=100|99=99|59=0|")) {
            for (final String changed : List.of("", "40=1|", "40=2|", "40=3|", "40=4|", "40=|", "59=1|", "59=6|",
                    "59=|", "59=A|", "40=2|59=3|")) {
                String body = "11=R-1|41=O-1|55=AAPL|54=" + side + "|38=120|44=101|99=99|" + changed;
                OeInputVenue venue = new OeInputVenue(everyFeature, ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL);
                out.add(venue.replace(side, original, body));
            }
        }
    }

    private static void execInstReplaces(final List<String> out) {
        for (final ExecInstCancelReplacePolicy policy : ExecInstCancelReplacePolicy.values()) {
            for (final boolean everyFeature : new boolean[] {false, true}) {
                for (final String execInst : EXEC_INSTS) {
                    out.add(policy + " " + new OeInputVenue(everyFeature, policy)
                            .replace("1", "40=2|44=100|59=0|", REPLACE + "18=" + execInst + "|"));
                }
            }
        }
    }

    private static void massCancels(final List<String> out) {
        for (final String type : VALUES) {
            for (final String body : List.of("530=" + type + "|11=Q-1|55=AAPL|", "11=Q-1|55=AAPL|530=" + type + "|",
                    "11=Q-1|530=" + type + "|")) {
                out.add(new OeInputVenue(true, ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL).massCancel(body));
            }
        }
        out.add(new OeInputVenue(true, ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL).massCancel("11=Q-1|55=AAPL|"));
        out.add(new OeInputVenue(true, ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL)
                .massCancel("530=1|530=7|11=Q-1|"));
    }

    /// The base message, and for each coded field: missing, each value first and last, and repeated.
    private static List<String> variants(final String base) {
        List<String> bodies = new ArrayList<>();
        bodies.add(base);
        for (final int tag : NUMERIC_TAGS) {
            addVariants(bodies, base, tag, VALUES);
        }
        addVariants(bodies, base, 18, EXEC_INSTS);
        return bodies;
    }

    private static void addVariants(final List<String> bodies, final String base, final int tag,
            final List<String> values) {
        String without = base.replaceAll("(?<=^|\\|)" + tag + "=[^|]*\\|", "");
        bodies.add(without);
        for (final String value : values) {
            String field = tag + "=" + value + "|";
            bodies.add(field + without);
            bodies.add(without + field);
            bodies.add(tag + "=1|" + without + field);
            bodies.add(field + without + tag + "=1|");
        }
    }
}
