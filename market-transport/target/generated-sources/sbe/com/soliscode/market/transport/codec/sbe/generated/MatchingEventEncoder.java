/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.transport.codec.sbe.generated;

import org.agrona.MutableDirectBuffer;


/**
 * Event from matching layer to session layer
 */
@SuppressWarnings("all")
public final class MatchingEventEncoder
{
    public static final int BLOCK_LENGTH = 136;
    public static final int TEMPLATE_ID = 2;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 2;
    public static final String SEMANTIC_VERSION = "1.1";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final MatchingEventEncoder parentMessage = this;
    private MutableDirectBuffer buffer;
    private int offset;
    private int limit;

    public int sbeBlockLength()
    {
        return BLOCK_LENGTH;
    }

    public int sbeTemplateId()
    {
        return TEMPLATE_ID;
    }

    public int sbeSchemaId()
    {
        return SCHEMA_ID;
    }

    public int sbeSchemaVersion()
    {
        return SCHEMA_VERSION;
    }

    public String sbeSemanticType()
    {
        return "";
    }

    public MutableDirectBuffer buffer()
    {
        return buffer;
    }

    public int offset()
    {
        return offset;
    }

    public MatchingEventEncoder wrap(final MutableDirectBuffer buffer, final int offset)
    {
        if (buffer != this.buffer)
        {
            this.buffer = buffer;
        }
        this.offset = offset;
        limit(offset + BLOCK_LENGTH);

        return this;
    }

    public MatchingEventEncoder wrapAndApplyHeader(
        final MutableDirectBuffer buffer, final int offset, final MessageHeaderEncoder headerEncoder)
    {
        headerEncoder
            .wrap(buffer, offset)
            .blockLength(BLOCK_LENGTH)
            .templateId(TEMPLATE_ID)
            .schemaId(SCHEMA_ID)
            .version(SCHEMA_VERSION);

        return wrap(buffer, offset + MessageHeaderEncoder.ENCODED_LENGTH);
    }

    public int encodedLength()
    {
        return limit - offset;
    }

    public int limit()
    {
        return limit;
    }

    public void limit(final int limit)
    {
        this.limit = limit;
    }

    public static int eventTypeId()
    {
        return 1;
    }

    public static int eventTypeSinceVersion()
    {
        return 0;
    }

    public static int eventTypeEncodingOffset()
    {
        return 0;
    }

    public static int eventTypeEncodingLength()
    {
        return 1;
    }

    public static String eventTypeMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short eventTypeNullValue()
    {
        return (short)255;
    }

    public static short eventTypeMinValue()
    {
        return (short)0;
    }

    public static short eventTypeMaxValue()
    {
        return (short)254;
    }

    public MatchingEventEncoder eventType(final short value)
    {
        buffer.putByte(offset + 0, (byte)value);
        return this;
    }


    public static int orderIdId()
    {
        return 2;
    }

    public static int orderIdSinceVersion()
    {
        return 0;
    }

    public static int orderIdEncodingOffset()
    {
        return 1;
    }

    public static int orderIdEncodingLength()
    {
        return 8;
    }

    public static String orderIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long orderIdNullValue()
    {
        return -9223372036854775808L;
    }

    public static long orderIdMinValue()
    {
        return -9223372036854775807L;
    }

    public static long orderIdMaxValue()
    {
        return 9223372036854775807L;
    }

    public MatchingEventEncoder orderId(final long value)
    {
        buffer.putLong(offset + 1, value, BYTE_ORDER);
        return this;
    }


    public static int execTypeId()
    {
        return 3;
    }

    public static int execTypeSinceVersion()
    {
        return 0;
    }

    public static int execTypeEncodingOffset()
    {
        return 9;
    }

    public static int execTypeEncodingLength()
    {
        return 1;
    }

    public static String execTypeMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short execTypeNullValue()
    {
        return (short)255;
    }

    public static short execTypeMinValue()
    {
        return (short)0;
    }

    public static short execTypeMaxValue()
    {
        return (short)254;
    }

    public MatchingEventEncoder execType(final short value)
    {
        buffer.putByte(offset + 9, (byte)value);
        return this;
    }


    public static int fillPriceId()
    {
        return 4;
    }

    public static int fillPriceSinceVersion()
    {
        return 0;
    }

    public static int fillPriceEncodingOffset()
    {
        return 10;
    }

    public static int fillPriceEncodingLength()
    {
        return 8;
    }

    public static String fillPriceMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long fillPriceNullValue()
    {
        return -9223372036854775808L;
    }

    public static long fillPriceMinValue()
    {
        return -9223372036854775807L;
    }

    public static long fillPriceMaxValue()
    {
        return 9223372036854775807L;
    }

    public MatchingEventEncoder fillPrice(final long value)
    {
        buffer.putLong(offset + 10, value, BYTE_ORDER);
        return this;
    }


    public static int fillQuantityId()
    {
        return 5;
    }

    public static int fillQuantitySinceVersion()
    {
        return 0;
    }

    public static int fillQuantityEncodingOffset()
    {
        return 18;
    }

    public static int fillQuantityEncodingLength()
    {
        return 8;
    }

    public static String fillQuantityMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long fillQuantityNullValue()
    {
        return -9223372036854775808L;
    }

    public static long fillQuantityMinValue()
    {
        return -9223372036854775807L;
    }

    public static long fillQuantityMaxValue()
    {
        return 9223372036854775807L;
    }

    public MatchingEventEncoder fillQuantity(final long value)
    {
        buffer.putLong(offset + 18, value, BYTE_ORDER);
        return this;
    }


    public static int leavesQuantityId()
    {
        return 6;
    }

    public static int leavesQuantitySinceVersion()
    {
        return 0;
    }

    public static int leavesQuantityEncodingOffset()
    {
        return 26;
    }

    public static int leavesQuantityEncodingLength()
    {
        return 8;
    }

    public static String leavesQuantityMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long leavesQuantityNullValue()
    {
        return -9223372036854775808L;
    }

    public static long leavesQuantityMinValue()
    {
        return -9223372036854775807L;
    }

    public static long leavesQuantityMaxValue()
    {
        return 9223372036854775807L;
    }

    public MatchingEventEncoder leavesQuantity(final long value)
    {
        buffer.putLong(offset + 26, value, BYTE_ORDER);
        return this;
    }


    public static int cumulativeQuantityId()
    {
        return 7;
    }

    public static int cumulativeQuantitySinceVersion()
    {
        return 0;
    }

    public static int cumulativeQuantityEncodingOffset()
    {
        return 34;
    }

    public static int cumulativeQuantityEncodingLength()
    {
        return 8;
    }

    public static String cumulativeQuantityMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long cumulativeQuantityNullValue()
    {
        return -9223372036854775808L;
    }

    public static long cumulativeQuantityMinValue()
    {
        return -9223372036854775807L;
    }

    public static long cumulativeQuantityMaxValue()
    {
        return 9223372036854775807L;
    }

    public MatchingEventEncoder cumulativeQuantity(final long value)
    {
        buffer.putLong(offset + 34, value, BYTE_ORDER);
        return this;
    }


    public static int eventSeqNoId()
    {
        return 8;
    }

    public static int eventSeqNoSinceVersion()
    {
        return 0;
    }

    public static int eventSeqNoEncodingOffset()
    {
        return 42;
    }

    public static int eventSeqNoEncodingLength()
    {
        return 8;
    }

    public static String eventSeqNoMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long eventSeqNoNullValue()
    {
        return -9223372036854775808L;
    }

    public static long eventSeqNoMinValue()
    {
        return -9223372036854775807L;
    }

    public static long eventSeqNoMaxValue()
    {
        return 9223372036854775807L;
    }

    public MatchingEventEncoder eventSeqNo(final long value)
    {
        buffer.putLong(offset + 42, value, BYTE_ORDER);
        return this;
    }


    public static int receiptTimestampNsId()
    {
        return 9;
    }

    public static int receiptTimestampNsSinceVersion()
    {
        return 0;
    }

    public static int receiptTimestampNsEncodingOffset()
    {
        return 52;
    }

    public static int receiptTimestampNsEncodingLength()
    {
        return 8;
    }

    public static String receiptTimestampNsMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long receiptTimestampNsNullValue()
    {
        return -9223372036854775808L;
    }

    public static long receiptTimestampNsMinValue()
    {
        return -9223372036854775807L;
    }

    public static long receiptTimestampNsMaxValue()
    {
        return 9223372036854775807L;
    }

    public MatchingEventEncoder receiptTimestampNs(final long value)
    {
        buffer.putLong(offset + 52, value, BYTE_ORDER);
        return this;
    }


    public static int executionTimestampNsId()
    {
        return 10;
    }

    public static int executionTimestampNsSinceVersion()
    {
        return 0;
    }

    public static int executionTimestampNsEncodingOffset()
    {
        return 60;
    }

    public static int executionTimestampNsEncodingLength()
    {
        return 8;
    }

    public static String executionTimestampNsMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long executionTimestampNsNullValue()
    {
        return -9223372036854775808L;
    }

    public static long executionTimestampNsMinValue()
    {
        return -9223372036854775807L;
    }

    public static long executionTimestampNsMaxValue()
    {
        return 9223372036854775807L;
    }

    public MatchingEventEncoder executionTimestampNs(final long value)
    {
        buffer.putLong(offset + 60, value, BYTE_ORDER);
        return this;
    }


    public static int clOrdIdId()
    {
        return 11;
    }

    public static int clOrdIdSinceVersion()
    {
        return 0;
    }

    public static int clOrdIdEncodingOffset()
    {
        return 72;
    }

    public static int clOrdIdEncodingLength()
    {
        return 64;
    }

    public static String clOrdIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static byte clOrdIdNullValue()
    {
        return (byte)0;
    }

    public static byte clOrdIdMinValue()
    {
        return (byte)32;
    }

    public static byte clOrdIdMaxValue()
    {
        return (byte)126;
    }

    public static int clOrdIdLength()
    {
        return 64;
    }


    public MatchingEventEncoder clOrdId(final int index, final byte value)
    {
        if (index < 0 || index >= 64)
        {
            throw new IndexOutOfBoundsException("index out of range: index=" + index);
        }

        final int pos = offset + 72 + (index * 1);
        buffer.putByte(pos, value);

        return this;
    }

    public static String clOrdIdCharacterEncoding()
    {
        return java.nio.charset.StandardCharsets.US_ASCII.name();
    }

    public MatchingEventEncoder putClOrdId(final byte[] src, final int srcOffset)
    {
        final int length = 64;
        if (srcOffset < 0 || srcOffset > (src.length - length))
        {
            throw new IndexOutOfBoundsException("Copy will go out of range: offset=" + srcOffset);
        }

        buffer.putBytes(offset + 72, src, srcOffset, length);

        return this;
    }

    public MatchingEventEncoder clOrdId(final String src)
    {
        final int length = 64;
        final int srcLength = null == src ? 0 : src.length();
        if (srcLength > length)
        {
            throw new IndexOutOfBoundsException("String too large for copy: byte length=" + srcLength);
        }

        buffer.putStringWithoutLengthAscii(offset + 72, src);

        for (int start = srcLength; start < length; ++start)
        {
            buffer.putByte(offset + 72 + start, (byte)0);
        }

        return this;
    }

    public MatchingEventEncoder clOrdId(final CharSequence src)
    {
        final int length = 64;
        final int srcLength = null == src ? 0 : src.length();
        if (srcLength > length)
        {
            throw new IndexOutOfBoundsException("CharSequence too large for copy: byte length=" + srcLength);
        }

        buffer.putStringWithoutLengthAscii(offset + 72, src);

        for (int start = srcLength; start < length; ++start)
        {
            buffer.putByte(offset + 72 + start, (byte)0);
        }

        return this;
    }

    public String toString()
    {
        if (null == buffer)
        {
            return "";
        }

        return appendTo(new StringBuilder()).toString();
    }

    public StringBuilder appendTo(final StringBuilder builder)
    {
        if (null == buffer)
        {
            return builder;
        }

        final MatchingEventDecoder decoder = new MatchingEventDecoder();
        decoder.wrap(buffer, offset, BLOCK_LENGTH, SCHEMA_VERSION);

        return decoder.appendTo(builder);
    }
}
