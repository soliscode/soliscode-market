/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

/// T-0197: writes and reads a [StatefulProjection]'s state — primitives, strings and whole
/// [FeedRow]s — over `DataOutputStream` / `DataInputStream`.
///
/// Thread safety: NOT thread-safe; one per save or restore.
public final class StateCodec {

    private static final byte TYPE_LONG = 1;
    private static final byte TYPE_DOUBLE = 2;
    private static final byte TYPE_BOOLEAN = 3;
    private static final byte TYPE_STRING = 4;

    private final ByteArrayOutputStream bytes;
    private final DataOutputStream out;
    private final DataInputStream in;

    private StateCodec(final ByteArrayOutputStream bytesArg, final DataOutputStream outArg,
            final DataInputStream inArg) {
        this.bytes = bytesArg;
        this.out = outArg;
        this.in = inArg;
    }

    /// Returns a codec to write a state into.
    ///
    /// @return a writer
    public static StateCodec writer() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(1024);
        return new StateCodec(bytes, new DataOutputStream(bytes), new DataInputStream(new ByteArrayInputStream(
                new byte[0])));
    }

    /// Returns a codec reading `state`.
    ///
    /// @param state a state written by a writer
    /// @return a reader
    public static StateCodec reader(final byte[] state) {
        ByteArrayOutputStream unused = new ByteArrayOutputStream(0);
        return new StateCodec(unused, new DataOutputStream(unused),
                new DataInputStream(new ByteArrayInputStream(state)));
    }

    /// Returns the bytes written so far.
    ///
    /// @return the state
    public byte[] toByteArray() {
        return bytes.toByteArray();
    }

    /// Writes an int.
    ///
    /// @param value the value
    /// @return this codec
    public StateCodec putInt(final int value) {
        try {
            out.writeInt(value);
            return this;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Writes a long.
    ///
    /// @param value the value
    /// @return this codec
    public StateCodec putLong(final long value) {
        try {
            out.writeLong(value);
            return this;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Writes a double.
    ///
    /// @param value the value
    /// @return this codec
    public StateCodec putDouble(final double value) {
        try {
            out.writeDouble(value);
            return this;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Writes a boolean.
    ///
    /// @param value the value
    /// @return this codec
    public StateCodec putBoolean(final boolean value) {
        try {
            out.writeBoolean(value);
            return this;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Writes a string.
    ///
    /// @param value the value
    /// @return this codec
    public StateCodec putString(final String value) {
        try {
            out.writeUTF(value);
            return this;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Writes a whole row: its envelope and every field.
    ///
    /// @param row the row
    /// @return this codec
    public StateCodec putRow(final FeedRow row) {
        putInt(row.version()).putLong(row.srcSeq()).putLong(row.timestampMillis());
        Map<String, Object> fields = row.fields();
        putInt(fields.size() - 3);
        for (final Map.Entry<String, Object> field : fields.entrySet()) {
            String name = field.getKey();
            if (FeedRow.VERSION.equals(name) || FeedRow.SOURCE_SEQ.equals(name) || FeedRow.TIMESTAMP.equals(name)) {
                continue;
            }
            putString(name);
            Object value = field.getValue();
            if (value instanceof Long l) {
                putInt(TYPE_LONG).putLong(l);
            } else if (value instanceof Double d) {
                putInt(TYPE_DOUBLE).putDouble(d);
            } else if (value instanceof Boolean b) {
                putInt(TYPE_BOOLEAN).putBoolean(b);
            } else {
                putInt(TYPE_STRING).putString(String.valueOf(value));
            }
        }
        return this;
    }

    /// Reads an int.
    ///
    /// @return the value
    public int getInt() {
        try {
            return in.readInt();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Reads a long.
    ///
    /// @return the value
    public long getLong() {
        try {
            return in.readLong();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Reads a double.
    ///
    /// @return the value
    public double getDouble() {
        try {
            return in.readDouble();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Reads a boolean.
    ///
    /// @return the value
    public boolean getBoolean() {
        try {
            return in.readBoolean();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Reads a string.
    ///
    /// @return the value
    public String getString() {
        try {
            return in.readUTF();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Reads a row written by [#putRow].
    ///
    /// @return the row
    public FeedRow getRow() {
        FeedRow.Builder row = FeedRow.builder(getInt(), getLong(), getLong());
        int fields = getInt();
        for (int i = 0; i < fields; i++) {
            String name = getString();
            int type = getInt();
            switch (type) {
                case TYPE_LONG -> row.int64(name, getLong());
                case TYPE_DOUBLE -> row.float64(name, getDouble());
                case TYPE_BOOLEAN -> row.bool(name, getBoolean());
                case TYPE_STRING -> row.string(name, getString());
                default -> throw new IllegalStateException("Unknown field type " + type + " in a saved row");
            }
        }
        return row.build();
    }
}
