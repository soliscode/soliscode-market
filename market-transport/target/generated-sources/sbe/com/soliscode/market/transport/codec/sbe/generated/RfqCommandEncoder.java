/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.transport.codec.sbe.generated;

import org.agrona.MutableDirectBuffer;


/**
 * Command from session layer to RFQ engine
 */
@SuppressWarnings("all")
public final class RfqCommandEncoder
{
    public static final int BLOCK_LENGTH = 72;
    public static final int TEMPLATE_ID = 5;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 2;
    public static final String SEMANTIC_VERSION = "1.1";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final RfqCommandEncoder parentMessage = this;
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

    public RfqCommandEncoder wrap(final MutableDirectBuffer buffer, final int offset)
    {
        if (buffer != this.buffer)
        {
            this.buffer = buffer;
        }
        this.offset = offset;
        limit(offset + BLOCK_LENGTH);

        return this;
    }

    public RfqCommandEncoder wrapAndApplyHeader(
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

    public static int commandTypeId()
    {
        return 1;
    }

    public static int commandTypeSinceVersion()
    {
        return 0;
    }

    public static int commandTypeEncodingOffset()
    {
        return 0;
    }

    public static int commandTypeEncodingLength()
    {
        return 1;
    }

    public static String commandTypeMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short commandTypeNullValue()
    {
        return (short)255;
    }

    public static short commandTypeMinValue()
    {
        return (short)0;
    }

    public static short commandTypeMaxValue()
    {
        return (short)254;
    }

    public RfqCommandEncoder commandType(final short value)
    {
        buffer.putByte(offset + 0, (byte)value);
        return this;
    }


    public static int sessionIdId()
    {
        return 2;
    }

    public static int sessionIdSinceVersion()
    {
        return 0;
    }

    public static int sessionIdEncodingOffset()
    {
        return 1;
    }

    public static int sessionIdEncodingLength()
    {
        return 2;
    }

    public static String sessionIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static int sessionIdNullValue()
    {
        return 65535;
    }

    public static int sessionIdMinValue()
    {
        return 0;
    }

    public static int sessionIdMaxValue()
    {
        return 65534;
    }

    public RfqCommandEncoder sessionId(final int value)
    {
        buffer.putShort(offset + 1, (short)value, BYTE_ORDER);
        return this;
    }


    public static int sideId()
    {
        return 3;
    }

    public static int sideSinceVersion()
    {
        return 0;
    }

    public static int sideEncodingOffset()
    {
        return 3;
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

    public RfqCommandEncoder side(final short value)
    {
        buffer.putByte(offset + 3, (byte)value);
        return this;
    }


    public static int timerTypeId()
    {
        return 4;
    }

    public static int timerTypeSinceVersion()
    {
        return 0;
    }

    public static int timerTypeEncodingOffset()
    {
        return 4;
    }

    public static int timerTypeEncodingLength()
    {
        return 1;
    }

    public static String timerTypeMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short timerTypeNullValue()
    {
        return (short)255;
    }

    public static short timerTypeMinValue()
    {
        return (short)0;
    }

    public static short timerTypeMaxValue()
    {
        return (short)254;
    }

    public RfqCommandEncoder timerType(final short value)
    {
        buffer.putByte(offset + 4, (byte)value);
        return this;
    }


    public static int quoteTypeId()
    {
        return 13;
    }

    public static int quoteTypeSinceVersion()
    {
        return 0;
    }

    public static int quoteTypeEncodingOffset()
    {
        return 5;
    }

    public static int quoteTypeEncodingLength()
    {
        return 1;
    }

    public static String quoteTypeMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short quoteTypeNullValue()
    {
        return (short)255;
    }

    public static short quoteTypeMinValue()
    {
        return (short)0;
    }

    public static short quoteTypeMaxValue()
    {
        return (short)254;
    }

    public RfqCommandEncoder quoteType(final short value)
    {
        buffer.putByte(offset + 5, (byte)value);
        return this;
    }


    public static int rfqIdId()
    {
        return 5;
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

    public RfqCommandEncoder rfqId(final long value)
    {
        buffer.putLong(offset + 8, value, BYTE_ORDER);
        return this;
    }


    public static int quoteIdId()
    {
        return 6;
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

    public RfqCommandEncoder quoteId(final long value)
    {
        buffer.putLong(offset + 16, value, BYTE_ORDER);
        return this;
    }


    public static int instrumentIdId()
    {
        return 7;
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

    public RfqCommandEncoder instrumentId(final int value)
    {
        buffer.putInt(offset + 24, value, BYTE_ORDER);
        return this;
    }


    public static int bidPriceId()
    {
        return 8;
    }

    public static int bidPriceSinceVersion()
    {
        return 0;
    }

    public static int bidPriceEncodingOffset()
    {
        return 32;
    }

    public static int bidPriceEncodingLength()
    {
        return 8;
    }

    public static String bidPriceMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long bidPriceNullValue()
    {
        return -9223372036854775808L;
    }

    public static long bidPriceMinValue()
    {
        return -9223372036854775807L;
    }

    public static long bidPriceMaxValue()
    {
        return 9223372036854775807L;
    }

    public RfqCommandEncoder bidPrice(final long value)
    {
        buffer.putLong(offset + 32, value, BYTE_ORDER);
        return this;
    }


    public static int askPriceId()
    {
        return 9;
    }

    public static int askPriceSinceVersion()
    {
        return 0;
    }

    public static int askPriceEncodingOffset()
    {
        return 40;
    }

    public static int askPriceEncodingLength()
    {
        return 8;
    }

    public static String askPriceMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long askPriceNullValue()
    {
        return -9223372036854775808L;
    }

    public static long askPriceMinValue()
    {
        return -9223372036854775807L;
    }

    public static long askPriceMaxValue()
    {
        return 9223372036854775807L;
    }

    public RfqCommandEncoder askPrice(final long value)
    {
        buffer.putLong(offset + 40, value, BYTE_ORDER);
        return this;
    }


    public static int bidQuantityId()
    {
        return 10;
    }

    public static int bidQuantitySinceVersion()
    {
        return 0;
    }

    public static int bidQuantityEncodingOffset()
    {
        return 48;
    }

    public static int bidQuantityEncodingLength()
    {
        return 8;
    }

    public static String bidQuantityMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long bidQuantityNullValue()
    {
        return -9223372036854775808L;
    }

    public static long bidQuantityMinValue()
    {
        return -9223372036854775807L;
    }

    public static long bidQuantityMaxValue()
    {
        return 9223372036854775807L;
    }

    public RfqCommandEncoder bidQuantity(final long value)
    {
        buffer.putLong(offset + 48, value, BYTE_ORDER);
        return this;
    }


    public static int askQuantityId()
    {
        return 11;
    }

    public static int askQuantitySinceVersion()
    {
        return 0;
    }

    public static int askQuantityEncodingOffset()
    {
        return 56;
    }

    public static int askQuantityEncodingLength()
    {
        return 8;
    }

    public static String askQuantityMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long askQuantityNullValue()
    {
        return -9223372036854775808L;
    }

    public static long askQuantityMinValue()
    {
        return -9223372036854775807L;
    }

    public static long askQuantityMaxValue()
    {
        return 9223372036854775807L;
    }

    public RfqCommandEncoder askQuantity(final long value)
    {
        buffer.putLong(offset + 56, value, BYTE_ORDER);
        return this;
    }


    public static int quantityId()
    {
        return 12;
    }

    public static int quantitySinceVersion()
    {
        return 0;
    }

    public static int quantityEncodingOffset()
    {
        return 64;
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

    public RfqCommandEncoder quantity(final long value)
    {
        buffer.putLong(offset + 64, value, BYTE_ORDER);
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

        final RfqCommandDecoder decoder = new RfqCommandDecoder();
        decoder.wrap(buffer, offset, BLOCK_LENGTH, SCHEMA_VERSION);

        return decoder.appendTo(builder);
    }
}
