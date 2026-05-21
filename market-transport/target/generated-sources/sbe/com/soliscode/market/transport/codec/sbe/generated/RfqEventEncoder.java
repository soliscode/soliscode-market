/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.transport.codec.sbe.generated;

import org.agrona.MutableDirectBuffer;


/**
 * Event from RFQ engine to session layer
 */
@SuppressWarnings("all")
public final class RfqEventEncoder
{
    public static final int BLOCK_LENGTH = 48;
    public static final int TEMPLATE_ID = 6;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 2;
    public static final String SEMANTIC_VERSION = "1.1";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final RfqEventEncoder parentMessage = this;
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

    public RfqEventEncoder wrap(final MutableDirectBuffer buffer, final int offset)
    {
        if (buffer != this.buffer)
        {
            this.buffer = buffer;
        }
        this.offset = offset;
        limit(offset + BLOCK_LENGTH);

        return this;
    }

    public RfqEventEncoder wrapAndApplyHeader(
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

    public RfqEventEncoder eventType(final short value)
    {
        buffer.putByte(offset + 0, (byte)value);
        return this;
    }


    public static int targetSessionIdId()
    {
        return 2;
    }

    public static int targetSessionIdSinceVersion()
    {
        return 0;
    }

    public static int targetSessionIdEncodingOffset()
    {
        return 1;
    }

    public static int targetSessionIdEncodingLength()
    {
        return 2;
    }

    public static String targetSessionIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static int targetSessionIdNullValue()
    {
        return 65535;
    }

    public static int targetSessionIdMinValue()
    {
        return 0;
    }

    public static int targetSessionIdMaxValue()
    {
        return 65534;
    }

    public RfqEventEncoder targetSessionId(final int value)
    {
        buffer.putShort(offset + 1, (short)value, BYTE_ORDER);
        return this;
    }


    public static int statusId()
    {
        return 3;
    }

    public static int statusSinceVersion()
    {
        return 0;
    }

    public static int statusEncodingOffset()
    {
        return 3;
    }

    public static int statusEncodingLength()
    {
        return 1;
    }

    public static String statusMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short statusNullValue()
    {
        return (short)255;
    }

    public static short statusMinValue()
    {
        return (short)0;
    }

    public static short statusMaxValue()
    {
        return (short)254;
    }

    public RfqEventEncoder status(final short value)
    {
        buffer.putByte(offset + 3, (byte)value);
        return this;
    }


    public static int rfqIdId()
    {
        return 4;
    }

    public static int rfqIdSinceVersion()
    {
        return 0;
    }

    public static int rfqIdEncodingOffset()
    {
        return 8;
    }

    public static int rfqIdEncodingLength()
    {
        return 8;
    }

    public static String rfqIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long rfqIdNullValue()
    {
        return -9223372036854775808L;
    }

    public static long rfqIdMinValue()
    {
        return -9223372036854775807L;
    }

    public static long rfqIdMaxValue()
    {
        return 9223372036854775807L;
    }

    public RfqEventEncoder rfqId(final long value)
    {
        buffer.putLong(offset + 8, value, BYTE_ORDER);
        return this;
    }


    public static int quoteIdId()
    {
        return 5;
    }

    public static int quoteIdSinceVersion()
    {
        return 0;
    }

    public static int quoteIdEncodingOffset()
    {
        return 16;
    }

    public static int quoteIdEncodingLength()
    {
        return 8;
    }

    public static String quoteIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long quoteIdNullValue()
    {
        return -9223372036854775808L;
    }

    public static long quoteIdMinValue()
    {
        return -9223372036854775807L;
    }

    public static long quoteIdMaxValue()
    {
        return 9223372036854775807L;
    }

    public RfqEventEncoder quoteId(final long value)
    {
        buffer.putLong(offset + 16, value, BYTE_ORDER);
        return this;
    }


    public static int instrumentIdId()
    {
        return 6;
    }

    public static int instrumentIdSinceVersion()
    {
        return 0;
    }

    public static int instrumentIdEncodingOffset()
    {
        return 24;
    }

    public static int instrumentIdEncodingLength()
    {
        return 4;
    }

    public static String instrumentIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static int instrumentIdNullValue()
    {
        return -2147483648;
    }

    public static int instrumentIdMinValue()
    {
        return -2147483647;
    }

    public static int instrumentIdMaxValue()
    {
        return 2147483647;
    }

    public RfqEventEncoder instrumentId(final int value)
    {
        buffer.putInt(offset + 24, value, BYTE_ORDER);
        return this;
    }


    public static int sideId()
    {
        return 7;
    }

    public static int sideSinceVersion()
    {
        return 0;
    }

    public static int sideEncodingOffset()
    {
        return 28;
    }

    public static int sideEncodingLength()
    {
        return 1;
    }

    public static String sideMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short sideNullValue()
    {
        return (short)255;
    }

    public static short sideMinValue()
    {
        return (short)0;
    }

    public static short sideMaxValue()
    {
        return (short)254;
    }

    public RfqEventEncoder side(final short value)
    {
        buffer.putByte(offset + 28, (byte)value);
        return this;
    }


    public static int priceId()
    {
        return 8;
    }

    public static int priceSinceVersion()
    {
        return 0;
    }

    public static int priceEncodingOffset()
    {
        return 32;
    }

    public static int priceEncodingLength()
    {
        return 8;
    }

    public static String priceMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long priceNullValue()
    {
        return -9223372036854775808L;
    }

    public static long priceMinValue()
    {
        return -9223372036854775807L;
    }

    public static long priceMaxValue()
    {
        return 9223372036854775807L;
    }

    public RfqEventEncoder price(final long value)
    {
        buffer.putLong(offset + 32, value, BYTE_ORDER);
        return this;
    }


    public static int quantityId()
    {
        return 9;
    }

    public static int quantitySinceVersion()
    {
        return 0;
    }

    public static int quantityEncodingOffset()
    {
        return 40;
    }

    public static int quantityEncodingLength()
    {
        return 8;
    }

    public static String quantityMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long quantityNullValue()
    {
        return -9223372036854775808L;
    }

    public static long quantityMinValue()
    {
        return -9223372036854775807L;
    }

    public static long quantityMaxValue()
    {
        return 9223372036854775807L;
    }

    public RfqEventEncoder quantity(final long value)
    {
        buffer.putLong(offset + 40, value, BYTE_ORDER);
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

        final RfqEventDecoder decoder = new RfqEventDecoder();
        decoder.wrap(buffer, offset, BLOCK_LENGTH, SCHEMA_VERSION);

        return decoder.appendTo(builder);
    }
}
