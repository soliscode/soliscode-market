/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.transport.codec.sbe.generated;

import org.agrona.DirectBuffer;


/**
 * Command from session layer to RFQ engine
 */
@SuppressWarnings("all")
public final class RfqCommandDecoder
{
    public static final int BLOCK_LENGTH = 72;
    public static final int TEMPLATE_ID = 5;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 2;
    public static final String SEMANTIC_VERSION = "1.1";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final RfqCommandDecoder parentMessage = this;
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

    public RfqCommandDecoder wrap(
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

    public RfqCommandDecoder wrapAndApplyHeader(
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

    public RfqCommandDecoder sbeRewind()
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

    public short commandType()
    {
        return ((short)(buffer.getByte(offset + 0) & 0xFF));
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

    public int sessionId()
    {
        return (buffer.getShort(offset + 1, BYTE_ORDER) & 0xFFFF);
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

    public short side()
    {
        return ((short)(buffer.getByte(offset + 3) & 0xFF));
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

    public short timerType()
    {
        return ((short)(buffer.getByte(offset + 4) & 0xFF));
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

    public short quoteType()
    {
        return ((short)(buffer.getByte(offset + 5) & 0xFF));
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

    public long rfqId()
    {
        return buffer.getLong(offset + 8, BYTE_ORDER);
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

    public long quoteId()
    {
        return buffer.getLong(offset + 16, BYTE_ORDER);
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

    public int instrumentId()
    {
        return buffer.getInt(offset + 24, BYTE_ORDER);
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

    public long bidPrice()
    {
        return buffer.getLong(offset + 32, BYTE_ORDER);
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

    public long askPrice()
    {
        return buffer.getLong(offset + 40, BYTE_ORDER);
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

    public long bidQuantity()
    {
        return buffer.getLong(offset + 48, BYTE_ORDER);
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

    public long askQuantity()
    {
        return buffer.getLong(offset + 56, BYTE_ORDER);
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

    public long quantity()
    {
        return buffer.getLong(offset + 64, BYTE_ORDER);
    }


    public String toString()
    {
        if (null == buffer)
        {
            return "";
        }

        final RfqCommandDecoder decoder = new RfqCommandDecoder();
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
        builder.append("[RfqCommand](sbeTemplateId=");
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
        builder.append("commandType=");
        builder.append(this.commandType());
        builder.append('|');
        builder.append("sessionId=");
        builder.append(this.sessionId());
        builder.append('|');
        builder.append("side=");
        builder.append(this.side());
        builder.append('|');
        builder.append("timerType=");
        builder.append(this.timerType());
        builder.append('|');
        builder.append("quoteType=");
        builder.append(this.quoteType());
        builder.append('|');
        builder.append("rfqId=");
        builder.append(this.rfqId());
        builder.append('|');
        builder.append("quoteId=");
        builder.append(this.quoteId());
        builder.append('|');
        builder.append("instrumentId=");
        builder.append(this.instrumentId());
        builder.append('|');
        builder.append("bidPrice=");
        builder.append(this.bidPrice());
        builder.append('|');
        builder.append("askPrice=");
        builder.append(this.askPrice());
        builder.append('|');
        builder.append("bidQuantity=");
        builder.append(this.bidQuantity());
        builder.append('|');
        builder.append("askQuantity=");
        builder.append(this.askQuantity());
        builder.append('|');
        builder.append("quantity=");
        builder.append(this.quantity());

        limit(originalLimit);

        return builder;
    }
    
    public RfqCommandDecoder sbeSkip()
    {
        sbeRewind();

        return this;
    }
}
