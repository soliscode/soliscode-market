/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.standard;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.jspecify.annotations.Nullable;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/// T-0182: a reference FIX dictionary (QuickFIX's XML form) read whole: each message's fields, with
/// the component each one is in, the structure of its groups, and each field's name and values.
///
/// Stricter than [StandardFix44]: [#problems] also checks each group's first field, the order of the
/// fields in it, its count, and that no field comes twice outside a group.
public final class FixDictionary {

    /// Where a field that is in no component is.
    public static final String MESSAGE = "(message)";

    private static final char SOH = '\u0001';

    private final Map<String, Element> messages = new HashMap<>();
    private final Map<String, Element> components = new HashMap<>();
    private final Map<String, Integer> tags = new HashMap<>();
    private final Map<Integer, String> names = new TreeMap<>();
    private final Map<Integer, Set<String>> values = new HashMap<>();
    private final Set<Integer> data = new HashSet<>();
    private final Element header;
    private final Element trailer;
    private final String sha256;

    private FixDictionary(final String resource) {
        try (InputStream in = Objects.requireNonNull(FixDictionary.class.getResourceAsStream(resource), resource)) {
            byte[] bytes = in.readAllBytes();
            sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Element root = factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes)).getDocumentElement();
            for (final Element f : children(child(root, "fields"))) {
                int tag = Integer.parseInt(f.getAttribute("number"));
                tags.put(f.getAttribute("name"), tag);
                names.put(tag, f.getAttribute("name"));
                if (Set.of("DATA", "XMLDATA").contains(f.getAttribute("type"))) {
                    data.add(tag);
                }
                Set<String> enums = new TreeSet<>();
                for (final Element v : children(f)) {
                    enums.add(v.getAttribute("enum"));
                }
                values.put(tag, enums);
            }
            header = child(root, "header");
            trailer = child(root, "trailer");
            for (final Element c : children(child(root, "components"))) {
                components.put(c.getAttribute("name"), c);
            }
            for (final Element m : children(child(root, "messages"))) {
                messages.put(m.getAttribute("msgtype"), m);
            }
        } catch (final IOException | ParserConfigurationException | SAXException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("cannot read " + resource, e);
        }
    }

    /// Reads the standard FIX 4.4 dictionary.
    ///
    /// @return the dictionary
    public static FixDictionary fix44() {
        return new FixDictionary("/fix/standard/FIX44.xml");
    }

    /// Reads the FIX 5.0 SP2 dictionary.
    ///
    /// @return the dictionary
    public static FixDictionary fix50Sp2() {
        return new FixDictionary("/fix/standard/FIX50SP2.xml");
    }

    /// Returns the file's SHA-256, which its README gives.
    ///
    /// @return the hash, in hex
    public String sha256() {
        return sha256;
    }

    /// Returns a field's name.
    ///
    /// @param tag the field's tag
    /// @return its name, or `null` when the dictionary does not have it
    public @Nullable String name(final int tag) {
        return names.get(tag);
    }

    /// Returns the values a field lists.
    ///
    /// @param tag the field's tag
    /// @return its values, empty when it lists none
    public Set<String> values(final int tag) {
        return values.getOrDefault(tag, Set.of());
    }

    /// Returns whether a field holds data, which may have an SOH in it.
    ///
    /// @param tag the field's tag
    /// @return whether it does
    public boolean isData(final int tag) {
        return data.contains(tag);
    }

    /// Returns the fields that hold data on a message, at any depth, each with its length field, which is
    /// the one listed just before it.
    ///
    /// @param msgType the message's type
    /// @return each data field's tag, by its length field's
    public Map<Integer, Integer> dataByLength(final String msgType) {
        Map<Integer, Integer> out = new TreeMap<>();
        collectData(message(msgType), out);
        return out;
    }

    /// Returns the fields that hold data in the standard header and trailer, as [#dataByLength] does.
    ///
    /// @return each data field's tag, by its length field's
    public Map<Integer, Integer> headerAndTrailerDataByLength() {
        Map<Integer, Integer> out = new TreeMap<>();
        collectData(header, out);
        collectData(trailer, out);
        return out;
    }

    private void collectData(final Element parent, final Map<Integer, Integer> out) {
        int before = 0;
        for (final Element e : children(parent)) {
            if (e.getTagName().equals("component")) {
                collectData(component(e.getAttribute("name")), out);
                before = 0;
            } else {
                int tag = tag(e.getAttribute("name"));
                if (isData(tag)) {
                    out.put(before, tag);
                }
                collectData(e, out);
                before = tag;
            }
        }
    }

    /// Returns a message's fields, at any depth, each group's counter among them.
    ///
    /// @param msgType the message's type
    /// @return each field's tag, with the outermost component of every place it is in, or [#MESSAGE]
    public Map<Integer, List<String>> fields(final String msgType) {
        Map<Integer, List<String>> out = new TreeMap<>();
        collect(message(msgType), MESSAGE, out);
        return out;
    }

    private void collect(final Element parent, final String owner, final Map<Integer, List<String>> out) {
        for (final Element e : children(parent)) {
            String name = e.getAttribute("name");
            if (e.getTagName().equals("component")) {
                collect(component(name), owner.equals(MESSAGE) ? name : owner, out);
            } else {
                out.computeIfAbsent(tag(name), t -> new ArrayList<>()).add(owner);
                collect(e, owner, out); // a group's fields; a field has none
            }
        }
    }

    /// Returns where a message body leaves the dictionary.
    ///
    /// @param body the body, from its `35=`, its fields separated by SOH, with no header or trailer
    /// @return one line for each problem, empty when there is none
    public List<String> problems(final String body) {
        List<int[]> sent = new ArrayList<>();
        List<String> text = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        split(body, sent, text, problems);
        if (sent.isEmpty() || sent.get(0)[0] != 35 || !messages.containsKey(text.get(0))) {
            problems.add("no known MsgType first");
            return problems;
        }
        check(layout(message(text.get(0)), true), sent, text, problems);
        return problems;
    }

    /// Splits a body into its fields' tags and values.
    private void split(final String body, final List<int[]> sent, final List<String> text,
            final List<String> problems) {
        for (final String field : body.split(String.valueOf(SOH), -1)) {
            int equals = field.indexOf('=');
            if (equals > 0) {
                int tag = Integer.parseInt(field.substring(0, equals));
                sent.add(new int[] {tag});
                text.add(field.substring(equals + 1));
                if (equals == field.length() - 1) {
                    problems.add(describe(tag) + " is empty");
                }
            } else if (!field.isEmpty()) {
                problems.add("not a field: " + field);
            }
        }
    }

    /// Checks a message's fields, after its MsgType, against its layout.
    private void check(final Map<Integer, Node> layout, final List<int[]> sent, final List<String> text,
            final List<String> problems) {
        Set<Integer> seen = new HashSet<>();
        int at = 1;
        while (at < sent.size()) {
            int tag = sent.get(at)[0];
            Node node = layout.get(tag);
            if (node == null) {
                problems.add(describe(tag) + " is not allowed here in 35=" + text.get(0));
            } else if (!seen.add(tag)) {
                problems.add(describe(tag) + " comes twice");
            }
            value(tag, text.get(at), problems);
            at = node != null && node.group() != null ? group(node, sent, text, at, problems) : at + 1;
        }
        for (final Map.Entry<Integer, Node> e : layout.entrySet()) {
            if (e.getValue().required() && !seen.contains(e.getKey())) {
                problems.add(describe(e.getKey()) + ", required, is missing");
            }
        }
    }

    /// Reads a group from its counter.
    ///
    /// @return the position after it
    private int group(final Node node, final List<int[]> sent, final List<String> text, final int counter,
            final List<String> problems) {
        Map<Integer, Node> layout = Objects.requireNonNull(node.group());
        List<Integer> order = new ArrayList<>(layout.keySet());
        int at = counter + 1;
        int entries = 0;
        int last = -1;
        while (at < sent.size() && layout.containsKey(sent.get(at)[0])) {
            int tag = sent.get(at)[0];
            int place = order.indexOf(tag);
            if (place == 0) {
                entries++;
            } else if (last < 0) {
                problems.add(describe(tag) + " starts the group of " + describe(sent.get(counter)[0]));
            } else if (place <= last) {
                problems.add(describe(tag) + " is out of order in the group of " + describe(sent.get(counter)[0]));
            }
            last = place;
            value(tag, text.get(at), problems);
            Node inner = Objects.requireNonNull(layout.get(tag));
            at = inner.group() != null ? group(inner, sent, text, at, problems) : at + 1;
        }
        if (!text.get(counter).equals(String.valueOf(entries))) {
            problems.add(describe(sent.get(counter)[0]) + " is " + text.get(counter) + " but there are " + entries);
        }
        return at;
    }

    private void value(final int tag, final String value, final List<String> problems) {
        Set<String> allowed = values(tag);
        if (!allowed.isEmpty() && !allowed.contains(value) && !(value.indexOf(' ') > 0
                && allowed.containsAll(List.of(value.split(" "))))) {
            problems.add(describe(tag) + " has no value " + value);
        }
    }

    /// A field's place: whether it is required, and a group's own layout, in its order.
    private record Node(boolean required, @Nullable Map<Integer, Node> group) { }

    private Map<Integer, Node> layout(final Element parent, final boolean required) {
        Map<Integer, Node> out = new LinkedHashMap<>();
        for (final Element e : children(parent)) {
            boolean isRequired = required && e.getAttribute("required").equals("Y");
            String name = e.getAttribute("name");
            switch (e.getTagName()) {
                case "component" -> out.putAll(layout(component(name), isRequired));
                case "group" -> out.put(tag(name), new Node(isRequired, layout(e, true)));
                default -> out.put(tag(name), new Node(isRequired, null));
            }
        }
        return out;
    }

    private String describe(final int tag) {
        String name = names.get(tag);
        return name != null ? name + " (" + tag + ")" : "tag " + tag;
    }

    private Element message(final String msgType) {
        return Objects.requireNonNull(messages.get(msgType), msgType);
    }

    private Element component(final String name) {
        return Objects.requireNonNull(components.get(name), name);
    }

    private int tag(final String name) {
        return Objects.requireNonNull(tags.get(name), name);
    }

    private static Element child(final Element parent, final String name) {
        return children(parent).stream().filter(e -> e.getTagName().equals(name)).findFirst().orElseThrow();
    }

    private static List<Element> children(final Element parent) {
        List<Element> out = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            if (nodes.item(i) instanceof Element e) {
                out.add(e);
            }
        }
        return out;
    }

    /// Returns a message's text as this class reads it.
    ///
    /// @param bytes the message's bytes
    /// @param length how many there are
    /// @return the text
    public static String text(final byte[] bytes, final int length) {
        return new String(bytes, 0, length, StandardCharsets.US_ASCII);
    }
}
