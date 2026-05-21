/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.transport.codec.sbe.generated;

import org.agrona.DirectBuffer;


/**
 * Event from matching layer to session layer
 */
@SuppressWarnings("all")
public final class MatchingEventDecoder
{
    public static final int BLOCK_LENGTH = 136;
    public static final int TEMPLATE_ID = 2;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 2;
    public static final String SEMANTIC_VERSION = "1.1";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final MatchingEventDecoder parentMessage = this;
    private DirectBuffer buffer;
    private int offset;
    private int limit;
    int actingBlockLength;
    int actingVersion;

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

    public DirectBuffer buffer()
    {
        return buffer;
    }

    public int offset()
    {
        return offset;
    }

    public MatchingEventDecoder wrap(
        final DirectBuffer buffer,
        final int offset,
        final int actingBlockLength,
        final int actingVersion)
    {
        if (buffer != this.buffer)
        {
            this.buffer = buffer;
        }
        this.offset = offset;
        this.actingBlockLength = actingBlockLength;
        this.actingVersion = actingVersion;
        limit(offset + actingBlockLength);

        return this;
    }

    public MatchingEventDecoder wrapAndApplyHeader(
        final DirectBuffer buffer,
        final int offset,
        final MessageHeaderDecoder headerDecoder)
    {
        headerDecoder.wrap(buffer, offset);

        final int templateId = headerDecoder.templateId();
        if (TEMPLATE_ID != templateId)
        {
            throw new IllegalStateException("Invalid TEMPLATE_ID: " + templateId);
        }

        return wrap(
            buffer,
            offset + MessageHeaderDecoder.ENCODED_LENGTH,
            headerDecoder.blockLength(),
            headerDecoder.version());
    }

    public MatchingEventDecoder sbeRewind()
    {
        return wrap(buffer, offset, actingBlockLength, actingVersion);
    }

    public int sbeDecodedLength()
    {
        final int currentLimit = limit();
        sbeSkip();
        final int decodedLength = encodedLength();
        limit(currentLimit);

        return decodedLength;
    }

    public int actingVersion()
    {
        return actingVersion;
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

    public short eventType()
    {
        return ((short)(buffer.getByte(offset + 0) & 0xFF));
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

    public long orderId()
    {
        return buffer.getLong(offset + 1, BYTE_ORDER);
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

    public short execType()
    {
        return ((short)(buffer.getByte(offset + 9) & 0xFF));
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

    public long fillPrice()
    {
        return buffer.getLong(offset + 10, BYTE_ORDER);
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

    public long fillQuantity()
    {
        return buffer.getLong(offset + 18, BYTE_ORDER);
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

    public long leavesQuantity()
    {
        return buffer.getLong(offset + 26, BYTE_ORDER);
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

    public long cumulativeQuantity()
    {
        return buffer.getLong(offset + 34, BYTE_ORDER);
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

    public long eventSeqNo()
    {
        return buffer.getLong(offset + 42, BYTE_ORDER);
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

    public long receiptTimestampNs()
    {
        return buffer.getLong(offset + 52, BYTE_ORDER);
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

    public long executionTimestampNs()
    {
        return buffer.getLong(offset + 60, BYTE_ORDER);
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


    public byte clOrdId(final int index)
    {
        if (index < 0 || index >= 64)
        {
            throw new IndexOutOfBoundsException("index out of range: index=" + index);
        }

        final int pos = offset + 72 + (index * 1);

        return buffer.getByte(pos);
    }


    public static String clOrdIdCharacterEncoding()
    {
        return java.nio.charset.StandardCharsets.US_ASCII.name();
    }

    public int getClOrdId(final byte[] dst, final int dstOffset)
    {
        final int length = 64;
        if (dstOffset < 0 || dstOffset > (dst.length - length))
        {
            throw new IndexOutOfBoundsException("Copy will go out of range: offset=" + dstOffset);
        }

        buffer.getBytes(offset + 72, dst, dstOffset, length);

        return length;
    }

    public String clOrdId()
    {
        final byte[] dst = new byte[64];
        buffer.getBytes(offset + 72, dst, 0, 64);

        int end = 0;
        for (; end < 64 && dst[end] != 0; ++end);

        return new String(dst, 0, end, java.nio.charset.StandardCharsets.US_ASCII);
    }


    public int getClOrdId(final Appendable value)
    {
        for (int i = 0; i < 64; ++i)
        {
            final int c = buffer.getByte(offset + 72 + i) & 0xFF;
            if (c == 0)
            {
                return i;
            }

            try
            {
                value.append(c > 127 ? '?' : (char)c);
            }
            catch (final java.io.IOException ex)
            {
                throw new java.io.UncheckedIOException(ex);
            }
        }

        return 64;
    }


    public String toString()
    {
        if (null == buffer)
        {
            return "";
        }

        final MatchingEventDecoder decoder = new MatchingEventDecoder();
        decoder.wrap(buffer, offset, actingBlockLength, actingVersion);

        return decoder.appendTo(new StringBuilder()).toString();
    }

    public StringBuilder appendTo(final StringBuilder builder)
    {
        if (null == buffer)
        {
            return builder;
        }

        final int originalLimit = limit();
        limit(offset + actingBlockLength);
        builder.append("[MatchingEvent](sbeTemplateId=");
        builder.append(TEMPLATE_ID);
        builder.append("|sbeSchemaId=");
        builder.append(SCHEMA_ID);
        builder.append("|sbeSchemaVersion=");
        if (parentMessage.actingVersion != SCHEMA_VERSION)
        {
            builder.append(parentMessage.actingVersion);
            builder.append('/');
        }
        builder.append(SCHEMA_VERSION);
        builder.append("|sbeBlockLength=");
        if (actingBlockLength != BLOCK_LENGTH)
        {
            builder.append(actingBlockLength);
            builder.append('/');
        }
        builder.append(BLOCK_LENGTH);
        builder.append("):");
        builder.append("eventType=");
        builder.append(this.eventType());
        builder.append('|');
        builder.append("orderId=");
        builder.append(this.orderId());
        builder.append('|');
        builder.append("execType=");
        builder.append(this.execType());
        builder.append('|');
        builder.append("fillPrice=");
        builder.append(this.fillPrice());
        builder.append('|');
        builder.append("fillQuantity=");
        builder.append(this.fillQuantity());
        builder.append('|');
        builder.append("leavesQuantity=");
        builder.append(this.leavesQuantity());
        builder.append('|');
        builder.append("cumulativeQuantity=");
        builder.append(this.cumulativeQuantity());
        builder.append('|');
        builder.append("eventSeqNo=");
        builder.append(this.eventSeqNo());
        builder.append('|');
        builder.append("receiptTimestampNs=");
        builder.append(this.receiptTimestampNs());
        builder.append('|');
        builder.append("executionTimestampNs=");
        builder.append(this.executionTimestampNs());
        builder.append('|');
        builder.append("clOrdId=");
        for (int i = 0; i < clOrdIdLength() && this.clOrdId(i) > 0; i++)
        {
            builder.append((char)this.clOrdId(i));
        }

        limit(originalLimit);

        return builder;
    }
    
    public MatchingEventDecoder sbeSkip()
    {
        sbeRewind();

        return this;
    }
}
