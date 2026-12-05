/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.standard;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.IntStream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182 (Feature 040 §6.2): every field FIX 5.0 SP2 has on `D`, `G` and `q` that FIX 4.4 does not,
/// and every field with a value only SP2 lists, is in exactly one class, and the dialect refuses
/// exactly the refused ones, by name.
///
/// What has to be classified is worked out here from the two reference dictionaries, and the
/// classes are written out below with their reasons. The dialect's own list is never the source.
/// **This proves that nothing is missing, not that a class is right:** the reasons are what a
/// reviewer checks against the FIX specification.
@Tag("unit")
class Sp2CompletenessTest {

    private static final FixDictionary FIX44 = FixDictionary.fix44();
    private static final FixDictionary SP2 = FixDictionary.fix50Sp2();
    private static final String REFUSED_FIELDS = "/fixoe/fix50sp2-refused-fields.txt";

    /// Read: the displayed quantity, and the throttle instruction (used from #376).
    private static final Set<Integer> SUPPORTED = Set.of(1138, 1685);

    /// Refused: each says when, how, how much, how visibly or with whom the order trades.
    private static final Map<String, String> REFUSED_COMPONENTS = Map.ofEntries(
            Map.entry("TriggeringInstruction", "when the order becomes active, and what it becomes"),
            Map.entry("PegInstructions", "its price follows the market (#479)"),
            Map.entry("MatchingInstructions", "what it may match"),
            Map.entry("ValueChecksGrp", "checks the client asks for, or asks to leave out"),
            Map.entry("DisclosureInstructionGrp", "what others may see of it"),
            Map.entry("StrategyParametersGrp", "an algorithm's parameters"),
            Map.entry("TargetParties", "who it may trade with"),
            Map.entry("RateSource", "where its price or rate is from"),
            Map.entry("DisplayInstruction", "how it is displayed, but for DisplayQty"),
            Map.entry("TrdRegPublicationGrp", "waivers: how the order is shown"),
            Map.entry("OrderAttributeGrp", "2594 has HIDDEN"),
            Map.entry("Stipulations", "its new types limit the quantity traded or shown"));

    /// Ignored: what is traded, who for, and what happens after the trade.
    private static final Map<String, String> IGNORED_COMPONENTS = Map.ofEntries(
            Map.entry("Instrument", "describes the security Symbol or SecurityID names"),
            Map.entry("UndInstrmtGrp", "describes the security"),
            Map.entry("FinancingDetails", "describes the agreement"),
            Map.entry("SpreadOrBenchmarkCurveData", "describes the benchmark"),
            Map.entry("Parties", "who the order is for; any PartyRole is refused (#486)"),
            Map.entry("PreAllocGrp", "how the trade is allocated after it"),
            Map.entry("CommissionData", "what is charged for it"),
            Map.entry("CommissionDataGrp", "what is charged for it"),
            Map.entry("TrdRegTimestamps", "when things happened, for a regulator"));

    /// Refused fields of the message itself.
    private static final Map<Integer, String> REFUSED = refused();

    /// Ignored fields of the message itself: they record or report something about the order.
    private static final Set<Integer> IGNORED = ignored();

    /// Fields both versions have whose new SP2 values could change how or when the order trades: the
    /// whole field is refused (the user's decision). 836 is with the pegs.
    private static final Map<Integer, String> REFUSED_FOR_NEW_VALUES = Map.of(
            388, "its discretion (#67)", 847, "its strategy (#484)",
            452, "56, 57, 84 and 85 can limit who it trades with (#486)",
            233, "can limit the quantity traded or shown",
            529, "F is Cross, and the specification does not say whether it must be crossed");

    /// Fields both versions have, with new SP2 values, that the dialect reads: the platform takes or refuses
    /// each value (T-0482: `PriceType`, Feature 040 §6.4; T-0483: `QtyType`, §6.5; T-0485: the trading
    /// session, §6.6).
    private static final Map<Integer, String> READ_WITH_NEW_VALUES = Map.of(423,
            "what the price means: converted or refused (#482)", 854,
            "what the quantity counts: taken as sent or refused (#483)",
            336, "the session it trades in: 1 taken, the rest refused (#485)",
            625, "the sub-session it trades in: 2 and 4 taken as OPG and CLO, the rest refused (#485)");

    /// The same, where the new values only describe the order, its parties, the instrument or the
    /// settlement, or are a Boolean's `Y` and `N` listed for the first time.
    private static final Set<Integer> IGNORED_NEW_VALUES = Set.of(13, 22, 63, 77, 114, 121, 167, 201, 221, 377, 447,
            528, 581, 582, 635, 660, 803, 865, 875, 919);

    /// Codes with rules of their own.
    private static final Set<Integer> CODES = Set.of(18, 40, 54, 59);

    /// Every field of SP2's PegInstructions, those FIX 4.4 has among them.
    private static final Set<Integer> PEGS = Set.of(211, 835, 836, 837, 838, 840, 1094, 1096, 1097, 1098, 1099);

    private final Fix50Sp2OeStandardPlugin plugin = new Fix50Sp2OeStandardPlugin();

    private static Map<Integer, String> refused() {
        Map<Integer, String> out = new LinkedHashMap<>();
        put(out, "an auction's instructions", 1805, 1803, 1804);
        put(out, "how its MinQty applies", 1822);
        put(out, "the steps it may trade in", 1089);
        put(out, "how far into the book it may trade", 1090, 2676);
        put(out, "what happens when it would match its own side", 2362, 2964);
        put(out, "which market segment it trades in", 1300);
        put(out, "where its price protection applies", 1092);
        put(out, "a price negotiated or paid in advance", 1740, 1741, 1742);
        put(out, "how long it is exposed", 1629, 1916);
        put(out, "when it is released, and how much", 1810, 1811);
        put(out, "it may be a duplicate that must not trade", 2829);
        put(out, "a copy must not become an order", 797);
        put(out, "can limit it to a systematic internaliser", 2704);
        put(out, "can name an order or a quote", 1080, 1081, 1806);
        put(out, "a change of party", 2679);
        return out;
    }

    private static Set<Integer> ignored() {
        Set<Integer> out = new HashSet<>(Set.of(2422, 1133, 2102, 1688, 2838, 2897, 2404, 2351, 2352, 1815, 1934,
                1091, 1390, 2899, 2795, 1816, 2525, 522, 2524));
        IntStream.rangeClosed(1028, 1032).forEach(out::add);
        IntStream.rangeClosed(1724, 1726).forEach(out::add);
        IntStream.rangeClosed(2882, 2884).forEach(out::add);
        return out;
    }

    private static void put(final Map<Integer, String> out, final String reason, final int... tags) {
        for (final int tag : tags) {
            assertThat(out.put(tag, reason)).as("%s is there once", tag).isNull();
        }
    }

    @Test
    @DisplayName("the reference dictionaries are the files their README names")
    void theReferenceDictionariesAreTheFilesTheirReadmeNames() throws IOException {
        try (InputStream in = Objects.requireNonNull(getClass().getResourceAsStream("/fix/standard/README.md"))) {
            String readme = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(readme).contains(FIX44.sha256()).contains(SP2.sha256());
        }
        assertThat(SP2.sha256()).isEqualTo("7d34e565586dd4096a08691d10e415b5a2fd531a8dadfcfc831daea419d3c3f3");
    }

    @Test
    @DisplayName("every field only SP2 has on D or G is in exactly one class, and no class has any other")
    void everyFieldOnlySp2HasIsInExactlyOneClass() {
        Set<String> components = new TreeSet<>();
        Set<Integer> ofTheMessage = new TreeSet<>();
        Set<Integer> all = new TreeSet<>();
        for (final String type : List.of("D", "G")) {
            onlySp2(type).forEach((tag, owners) -> {
                all.add(tag);
                for (final String owner : owners) {
                    if (owner.equals(FixDictionary.MESSAGE)) {
                        ofTheMessage.add(tag);
                    } else {
                        components.add(owner);
                    }
                }
            });
        }
        assertThat(all).as("as the design has it").hasSize(2634);
        Set<String> classified = new TreeSet<>(REFUSED_COMPONENTS.keySet());
        assertThat(classified).doesNotContainAnyElementsOf(IGNORED_COMPONENTS.keySet());
        classified.addAll(IGNORED_COMPONENTS.keySet());
        assertThat(components).containsExactlyInAnyOrderElementsOf(classified);

        Set<Integer> fields = new TreeSet<>(REFUSED.keySet());
        assertThat(fields).doesNotContainAnyElementsOf(IGNORED).doesNotContainAnyElementsOf(SUPPORTED);
        fields.addAll(IGNORED);
        ofTheMessage.removeAll(SUPPORTED);
        assertThat(ofTheMessage).containsExactlyInAnyOrderElementsOf(fields);
    }

    @Test
    @DisplayName("every field with a value only SP2 lists is in exactly one class")
    void everyFieldWithAValueOnlySp2ListsIsInExactlyOneClass() {
        Set<Integer> withNewValues = new TreeSet<>();
        for (final String type : List.of("D", "G")) {
            Set<Integer> fix44 = FIX44.fields(type).keySet();
            for (final int tag : SP2.fields(type).keySet()) {
                if (fix44.contains(tag) && !FIX44.values(tag).containsAll(SP2.values(tag))) {
                    withNewValues.add(tag);
                }
            }
        }
        List<Integer> classified = new ArrayList<>(REFUSED_FOR_NEW_VALUES.keySet());
        classified.addAll(READ_WITH_NEW_VALUES.keySet());
        classified.addAll(IGNORED_NEW_VALUES);
        classified.addAll(CODES);
        classified.add(836);
        assertThat(classified).doesNotHaveDuplicates().hasSize(34);
        assertThat(withNewValues).containsExactlyInAnyOrderElementsOf(classified);
        assertThat(PEGS).containsExactlyInAnyOrderElementsOf(SP2.fields("D").entrySet().stream()
                .filter(e -> e.getValue().contains("PegInstructions")).map(Map.Entry::getKey).toList());
    }

    @Test
    @DisplayName("the dialect refuses exactly the refused fields of D and G, by name, empty or not")
    void theDialectRefusesExactlyTheRefusedFieldsOfDAndG() {
        Set<Integer> read = Set.of(1, 11, 18, 21, 22, 38, 40, 41, 44, 48, 54, 55, 59, 99, 110, 111, 126, 231, 336,
                386, 423, 432, 625, 854, 1138, 1685);
        for (final String type : List.of("D", "G")) {
            Set<Integer> expected = new TreeSet<>();
            onlySp2(type).forEach((tag, owners) -> {
                if (!SUPPORTED.contains(tag) && (REFUSED.containsKey(tag)
                        || owners.stream().anyMatch(REFUSED_COMPONENTS::containsKey))) {
                    expected.add(tag);
                }
            });
            expected.addAll(REFUSED_FOR_NEW_VALUES.keySet());
            expected.addAll(PEGS);
            for (final int tag : SP2.fields(type).keySet()) {
                if (read.contains(tag)) {
                    continue;
                }
                for (final String value : List.of("1", "")) {
                    OeRequestProblem problem = problem(type,
                            "11=C|41=O|55=A|54=1|38=1|40=1|" + tag + "=" + value + "|");
                    assertThat(problem).as("%s %s %s", type, tag, SP2.name(tag)).isEqualTo(expected.contains(tag)
                            ? new OeRequestProblem(OeRequestProblem.Kind.UNSUPPORTED_FIELD,
                                    Objects.requireNonNull(SP2.name(tag)), tag, null) : null);
                }
            }
            assertThat(SP2.fields(type).keySet()).containsAll(expected);
        }
    }

    @Test
    @DisplayName("every field of a mass cancel is in exactly one class, for type 1 and type 7, by name")
    void everyFieldOfAMassCancelIsInExactlyOneClass() {
        Set<Integer> usedOrInformational = Set.of(11, 54, 530, 526, 60, 58, 354, 355);
        Set<Integer> narrowing = Set.of(336, 625, 1300, 1301);
        Set<Integer> namesTheInstrument = Set.of(22, 48, 55); // used on both types (T-0487)
        Set<String> refusedComponents = Set.of("Parties", "TargetParties", "UnderlyingInstrument");
        for (final Map.Entry<Integer, List<String>> field : SP2.fields("q").entrySet()) {
            int tag = field.getKey();
            assertThat(field.getValue()).as("%s is in one place", tag).hasSize(1);
            String owner = field.getValue().get(0);
            boolean always = narrowing.contains(tag) || refusedComponents.contains(owner);
            boolean instrument = owner.equals("Instrument");
            assertThat(List.of(usedOrInformational.contains(tag), always, instrument)).as("%s's class", tag)
                    .containsOnlyOnce(true);
            if (tag == 530) {
                continue;
            }
            for (final String type : List.of("1", "7")) {
                boolean refused = always
                        || instrument && type.equals("7") && !namesTheInstrument.contains(tag);
                for (final String body : List.of("530=" + type + "|" + tag + "=1|", tag + "=1|530=" + type + "|")) {
                    assertThat(problem("q", body)).as("%s %s", body, SP2.name(tag)).isEqualTo(refused
                            ? new OeRequestProblem(OeRequestProblem.Kind.UNSUPPORTED_FIELD,
                                    Objects.requireNonNull(SP2.name(tag)), tag, null) : null);
                }
            }
        }
    }

    @Test
    @DisplayName("the dialect's list has each field once, by its SP2 name, and only on messages that have it")
    void theDialectsListHasEachFieldOnce() throws IOException {
        Map<Character, String> messages = Map.of('D', "D", 'G', "G", 'q', "q", '7', "q");
        Set<Integer> listed = new HashSet<>();
        try (InputStream in = Objects.requireNonNull(
                Fix50Sp2OeStandardPlugin.class.getResourceAsStream(REFUSED_FIELDS))) {
            for (final String line : new String(in.readAllBytes(), StandardCharsets.US_ASCII).lines()
                    .filter(l -> !l.startsWith("#")).toList()) {
                String[] words = line.split(" ", -1);
                int tag = Integer.parseInt(words[0]);
                assertThat(words).as(line).hasSize(3);
                assertThat(listed.add(tag)).as("%s is there once", line).isTrue();
                assertThat(words[1]).as(line).isEqualTo(SP2.name(tag));
                assertThat(words[2]).as(line).matches("D?G?q?7?").isNotEmpty();
                for (final char message : words[2].toCharArray()) {
                    assertThat(SP2.fields(Objects.requireNonNull(messages.get(message)))).as(line).containsKey(tag);
                }
            }
        }
        assertThat(listed).as("2,659 but for 22, 48, 54 and 55 (T-0487), 423 (T-0482) and 854 (T-0483)")
                .hasSize(2653);
    }

    @Test
    @DisplayName("every value the dialect reads is in one place in its message, and in no repeating group")
    void everyValueTheDialectReadsIsInOnePlace() {
        Map<String, Set<Integer>> read = Map.of(
                "D", Set.of(1, 11, 18, 21, 22, 38, 40, 44, 48, 54, 55, 59, 99, 110, 111, 126, 231, 423, 432, 854,
                        1138, 1685),
                "G", Set.of(1, 11, 18, 21, 22, 38, 40, 41, 44, 48, 54, 55, 59, 99, 110, 111, 126, 231, 423, 432,
                        854, 1138, 1685),
                "F", Set.of(11, 22, 41, 48, 55), "q", Set.of(11, 22, 48, 54, 55, 530), "BE", Set.of(553, 923, 924));
        read.forEach((type, tags) -> {
            for (final int tag : tags) {
                assertThat(SP2.fields(type).get(tag)).as("%s in %s", tag, type).hasSize(1);
                String repeated = "35=" + type + "\u0001" + tag + "=1\u0001" + tag + "=1\u0001";
                assertThat(SP2.problems(repeated)).as("%s in %s is in no group", tag, type)
                        .contains(SP2.name(tag) + " (" + tag + ") comes twice");
                if (!type.equals("BE")) {
                    String type530 = type.equals("q") && tag != 530 ? "530=1|" : "";
                    assertThat(problem(type, type530 + tag + "=1|" + tag + "=1|")).as("%s in %s", tag, type)
                            .isEqualTo(new OeRequestProblem(OeRequestProblem.Kind.REPEATED_FIELD, SP2.name(tag),
                                    tag, null));
                }
            }
        });
    }

    @Test
    @DisplayName("T-0485: the trading-session group the dialect reads is in one place on D and G, and nowhere else")
    void theTradingSessionGroupIsInOnePlace() {
        for (final String type : List.of("D", "G")) {
            for (final int tag : List.of(386, 336, 625)) {
                assertThat(SP2.fields(type).get(tag)).as("%s in %s", tag, type).hasSize(1);
            }
        }
    }

    @Test
    @DisplayName("every data field of the messages the dialect reads is read by its length")
    void everyDataFieldIsReadByItsLength() {
        for (final String type : List.of("D", "F", "G", "q", "BE")) {
            Map<Integer, Integer> data = SP2.dataByLength(type);
            assertThat(data.values()).as(type).containsExactlyInAnyOrderElementsOf(
                    SP2.fields(type).keySet().stream().filter(SP2::isData).toList());
            data.forEach((length, tag) -> {
                assertThat(SP2.name(length)).as("%s's length", tag).matches(".*Len(gth)?");
                int id = type.equals("BE") ? 923 : 11;
                String inside = "x|" + id + "=INSIDE|y";
                String body = id + "=ID|" + length + "=" + inside.length() + "|" + tag + "=" + inside + "|58=end|";
                assertThat(id(type, body)).as("%s: %s (%d)", type, SP2.name(tag), tag).isEqualTo("ID");
            });
        }
    }

    @Test
    @DisplayName("a pair is data only on a message that has it, but the header's and trailer's are on every one")
    void aPairIsDataOnlyOnAMessageThatHasIt() {
        List<String> types = List.of("D", "F", "G", "q", "BE");
        Map<Integer, Integer> standard = FIX44.headerAndTrailerDataByLength(); // SP2's file has neither
        assertThat(standard).containsOnly(Map.entry(90, 91), Map.entry(93, 89), Map.entry(212, 213));
        Map<Integer, Integer> all = new LinkedHashMap<>(standard);
        types.forEach(type -> all.putAll(SP2.dataByLength(type)));
        for (final String type : types) {
            int id = type.equals("BE") ? 923 : 11;
            all.forEach((length, tag) -> {
                String inside = "x|" + id + "=INSIDE|y";
                String body = id + "=ID|" + length + "=" + inside.length() + "|" + tag + "=" + inside + "|58=end|";
                boolean has = standard.containsKey(length) || SP2.dataByLength(type).containsKey(length);
                assertThat(id(type, body)).as("%s/%s on %s", length, tag, type).isEqualTo(has ? "ID" : "INSIDE");
            });
        }
    }

    /// The `ClOrdID (11)` the dialect reads, or a UserRequest's `UserRequestID (923)`.
    private String id(final String type, final String body) {
        byte[] message = ("35=" + type + "|" + body).replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
        List<String> ids = new ArrayList<>();
        if (type.equals("BE")) {
            plugin.throttleExtension().decodeUserRequest(message, 0, message.length,
                    view -> ids.add(view.userRequestId().toString()));
        } else {
            plugin.decodeApplicationMessage(type.charAt(0), message, 0, message.length, new OeRequestSink() {
                @Override
                public void onNewOrder(final OeNewOrderView view) {
                    ids.add(view.clOrdId().toString());
                }

                @Override
                public void onCancelReplace(final OeCancelReplaceView view) {
                    ids.add(view.clOrdId().toString());
                }

                @Override
                public void onMassCancel(final OeMassCancelView view) {
                    ids.add(view.clOrdId().toString());
                }

                @Override
                public void onCancel(final OeCancelView view) {
                    ids.add(view.clOrdId().toString());
                }
            });
        }
        assertThat(ids).hasSize(1);
        return ids.get(0);
    }

    /// The fields SP2 has on a message and FIX 4.4 does not.
    private static Map<Integer, List<String>> onlySp2(final String type) {
        Map<Integer, List<String>> out = SP2.fields(type);
        out.keySet().removeAll(FIX44.fields(type).keySet());
        return out;
    }

    private @Nullable OeRequestProblem problem(final String type, final String body) {
        byte[] message = ("35=" + type + "|" + body).replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
        List<OeRequestProblem> problems = new ArrayList<>();
        int[] seen = new int[1];
        plugin.decodeApplicationMessage(type.charAt(0), message, 0, message.length, new OeRequestSink() {
            private void add(final @Nullable OeRequestProblem problem) {
                seen[0]++;
                if (problem != null) {
                    problems.add(problem);
                }
            }

            @Override
            public void onNewOrder(final OeNewOrderView view) {
                add(view.problem());
            }

            @Override
            public void onCancelReplace(final OeCancelReplaceView view) {
                add(view.problem());
            }

            @Override
            public void onMassCancel(final OeMassCancelView view) {
                add(view.problem());
            }

            @Override
            public void onCancel(final OeCancelView view) {
                add(view.problem());
            }
        });
        assertThat(seen[0]).isEqualTo(1);
        return problems.isEmpty() ? null : problems.get(0);
    }
}
