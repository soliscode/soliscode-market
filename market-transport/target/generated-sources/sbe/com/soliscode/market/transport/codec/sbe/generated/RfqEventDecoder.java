/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.transport.codec.sbe.generated;

import org.agrona.DirectBuffer;


/**
 * Event from RFQ engine to session layer
 */
@SuppressWarnings("all")
public final class RfqEventDecoder
{
    public static final int BLOCK_LENGTH = 48;
    public static final int TEMPLATE_ID = 6;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 2;
    public static final String SEMANTIC_VERSION = "1.1";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final RfqEventDecoder parentMessage = this;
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

    public RfqEventDecoder wrap(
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

    public RfqEventDecoder wrapAndApplyHeader(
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

    public RfqEventDecoder sbeRewind()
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

    public int targetSessionId()
    {
        return (buffer.getShort(offset + 1, BYTE_ORDER) & 0xFFFF);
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

    public short status()
    {
        return ((short)(buffer.getByte(offset + 3) & 0xFF));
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

    public long rfqId()
    {
        return buffer.getLong(offset + 8, BYTE_ORDER);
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

    public long quoteId()
    {
        return buffer.getLong(offset + 16, BYTE_ORDER);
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

    public int instrumentId()
    {
        return buffer.getInt(offset + 24, BYTE_ORDER);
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

    public short side()
    {
        return ((short)(buffer.getByte(offset + 28) & 0xFF));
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

    public long price()
    {
        return buffer.getLong(offset + 32, BYTE_ORDER);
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

    public long quantity()
    {
        return buffer.getLong(offset + 40, BYTE_ORDER);
    }


    public String toString()
    {
        if (null == buffer)
        {
            return "";
        }

        final RfqEventDecoder decoder = new RfqEventDecoder();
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
        builder.append("[RfqEvent](sbeTemplateId=");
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
        builder.append("targetSessionId=");
        builder.append(this.targetSessionId());
        builder.append('|');
        builder.append("status=");
        builder.append(this.status());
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
        builder.append("side=");
        builder.append(this.side());
        builder.append('|');
        builder.append("price=");
        builder.append(this.price());
        builder.append('|');
        builder.append("quantity=");
        builder.append(this.quantity());

        limit(originalLimit);

        return builder;
    }
    
    public RfqEventDecoder sbeSkip()
    {
        sbeRewind();

        return this;
    }
}
