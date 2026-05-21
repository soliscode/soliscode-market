/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.marketdata.sbe.v1.generated;

import org.agrona.MutableDirectBuffer;


/**
 * Venue-wide event (session start/end, market state)
 */
@SuppressWarnings("all")
public final class SystemEventEncoder
{
    public static final int BLOCK_LENGTH = 18;
    public static final int TEMPLATE_ID = 5;
    public static final int SCHEMA_ID = 200;
    public static final int SCHEMA_VERSION = 1;
    public static final String SEMANTIC_VERSION = "1.0";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final SystemEventEncoder parentMessage = this;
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

    public SystemEventEncoder wrap(final MutableDirectBuffer buffer, final int offset)
    {
        if (buffer != this.buffer)
        {
            this.buffer = buffer;
        }
        this.offset = offset;
        limit(offset + BLOCK_LENGTH);

        return this;
    }

    public SystemEventEncoder wrapAndApplyHeader(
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

    public static int seqNumId()
    {
        return 1;
    }

    public static int seqNumSinceVersion()
    {
        return 0;
    }

    public static int seqNumEncodingOffset()
    {
        return 0;
    }

    public static int seqNumEncodingLength()
    {
        return 8;
    }

    public static String seqNumMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long seqNumNullValue()
    {
        return 0xffffffffffffffffL;
    }

    public static long seqNumMinValue()
    {
        return 0x0L;
    }

    public static long seqNumMaxValue()
    {
        return 0xfffffffffffffffeL;
    }

    public SystemEventEncoder seqNum(final long value)
    {
        buffer.putLong(offset + 0, value, BYTE_ORDER);
        return this;
    }


    public static int sendTimeId()
    {
        return 2;
    }

    public static int sendTimeSinceVersion()
    {
        return 0;
    }

    public static int sendTimeEncodingOffset()
    {
        return 8;
    }

    public static int sendTimeEncodingLength()
    {
        return 8;
    }

    public static String sendTimeMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long sendTimeNullValue()
    {
        return 0xffffffffffffffffL;
    }

    public static long sendTimeMinValue()
    {
        return 0x0L;
    }

    public static long sendTimeMaxValue()
    {
        return 0xfffffffffffffffeL;
    }

    public SystemEventEncoder sendTime(final long value)
    {
        buffer.putLong(offset + 8, value, BYTE_ORDER);
        return this;
    }


    public static int eventCodeId()
    {
        return 3;
    }

    public static int eventCodeSinceVersion()
    {
        return 0;
    }

    public static int eventCodeEncodingOffset()
    {
        return 16;
    }

    public static int eventCodeEncodingLength()
    {
        return 2;
    }

    public static String eventCodeMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public SystemEventEncoder eventCode(final SystemEventCode value)
    {
        buffer.putShort(offset + 16, (short)value.value(), BYTE_ORDER);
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

        final SystemEventDecoder decoder = new SystemEventDecoder();
        decoder.wrap(buffer, offset, BLOCK_LENGTH, SCHEMA_VERSION);

        return decoder.appendTo(builder);
    }
}
