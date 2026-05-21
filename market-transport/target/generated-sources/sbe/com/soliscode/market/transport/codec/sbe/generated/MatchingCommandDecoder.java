/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.transport.codec.sbe.generated;

import org.agrona.DirectBuffer;


/**
 * Command from session layer to matching layer
 */
@SuppressWarnings("all")
public final class MatchingCommandDecoder
{
    public static final int BLOCK_LENGTH = 164;
    public static final int TEMPLATE_ID = 1;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 2;
    public static final String SEMANTIC_VERSION = "1.1";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final MatchingCommandDecoder parentMessage = this;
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

    public MatchingCommandDecoder wrap(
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

    public MatchingCommandDecoder wrapAndApplyHeader(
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

    public MatchingCommandDecoder sbeRewind()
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


    public static int instrumentIdId()
    {
        return 3;
    }

    public static int instrumentIdSinceVersion()
    {
        return 0;
    }

    public static int instrumentIdEncodingOffset()
    {
        return 3;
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
        return buffer.getInt(offset + 3, BYTE_ORDER);
    }


    public static int orderIdId()
    {
        return 4;
    }

    public static int orderIdSinceVersion()
    {
        return 0;
    }

    public static int orderIdEncodingOffset()
    {
        return 7;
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
        return buffer.getLong(offset + 7, BYTE_ORDER);
    }


    public static int sideId()
    {
        return 5;
    }

    public static int sideSinceVersion()
    {
        return 0;
    }

    public static int sideEncodingOffset()
    {
        return 15;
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
        return ((short)(buffer.getByte(offset + 15) & 0xFF));
    }


    public static int orderTypeId()
    {
        return 6;
    }

    public static int orderTypeSinceVersion()
    {
        return 0;
    }

    public static int orderTypeEncodingOffset()
    {
        return 16;
    }

    public static int orderTypeEncodingLength()
    {
        return 1;
    }

    public static String orderTypeMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short orderTypeNullValue()
    {
        return (short)255;
    }

    public static short orderTypeMinValue()
    {
        return (short)0;
    }

    public static short orderTypeMaxValue()
    {
        return (short)254;
    }

    public short orderType()
    {
        return ((short)(buffer.getByte(offset + 16) & 0xFF));
    }


    public static int accountIdId()
    {
        return 7;
    }

    public static int accountIdSinceVersion()
    {
        return 0;
    }

    public static int accountIdEncodingOffset()
    {
        return 17;
    }

    public static int accountIdEncodingLength()
    {
        return 4;
    }

    public static String accountIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static int accountIdNullValue()
    {
        return -2147483648;
    }

    public static int accountIdMinValue()
    {
        return -2147483647;
    }

    public static int accountIdMaxValue()
    {
        return 2147483647;
    }

    public int accountId()
    {
        return buffer.getInt(offset + 17, BYTE_ORDER);
    }


    public static int firmIdId()
    {
        return 12;
    }

    public static int firmIdSinceVersion()
    {
        return 0;
    }

    public static int firmIdEncodingOffset()
    {
        return 21;
    }

    public static int firmIdEncodingLength()
    {
        return 4;
    }

    public static String firmIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static int firmIdNullValue()
    {
        return -2147483648;
    }

    public static int firmIdMinValue()
    {
        return -2147483647;
    }

    public static int firmIdMaxValue()
    {
        return 2147483647;
    }

    public int firmId()
    {
        return buffer.getInt(offset + 21, BYTE_ORDER);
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
        return 25;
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
        return buffer.getLong(offset + 25, BYTE_ORDER);
    }


    public static int stopPriceId()
    {
        return 9;
    }

    public static int stopPriceSinceVersion()
    {
        return 0;
    }

    public static int stopPriceEncodingOffset()
    {
        return 33;
    }

    public static int stopPriceEncodingLength()
    {
        return 8;
    }

    public static String stopPriceMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long stopPriceNullValue()
    {
        return -9223372036854775808L;
    }

    public static long stopPriceMinValue()
    {
        return -9223372036854775807L;
    }

    public static long stopPriceMaxValue()
    {
        return 9223372036854775807L;
    }

    public long stopPrice()
    {
        return buffer.getLong(offset + 33, BYTE_ORDER);
    }


    public static int quantityId()
    {
        return 10;
    }

    public static int quantitySinceVersion()
    {
        return 0;
    }

    public static int quantityEncodingOffset()
    {
        return 41;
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
        return buffer.getLong(offset + 41, BYTE_ORDER);
    }


    public static int displayQuantityId()
    {
        return 13;
    }

    public static int displayQuantitySinceVersion()
    {
        return 0;
    }

    public static int displayQuantityEncodingOffset()
    {
        return 49;
    }

    public static int displayQuantityEncodingLength()
    {
        return 8;
    }

    public static String displayQuantityMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long displayQuantityNullValue()
    {
        return -9223372036854775808L;
    }

    public static long displayQuantityMinValue()
    {
        return -9223372036854775807L;
    }

    public static long displayQuantityMaxValue()
    {
        return 9223372036854775807L;
    }

    public long displayQuantity()
    {
        return buffer.getLong(offset + 49, BYTE_ORDER);
    }


    public static int minQuantityId()
    {
        return 11;
    }

    public static int minQuantitySinceVersion()
    {
        return 0;
    }

    public static int minQuantityEncodingOffset()
    {
        return 57;
    }

    public static int minQuantityEncodingLength()
    {
        return 8;
    }

    public static String minQuantityMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long minQuantityNullValue()
    {
        return -9223372036854775808L;
    }

    public static long minQuantityMinValue()
    {
        return -9223372036854775807L;
    }

    public static long minQuantityMaxValue()
    {
        return 9223372036854775807L;
    }

    public long minQuantity()
    {
        return buffer.getLong(offset + 57, BYTE_ORDER);
    }


    public static int execInstFlagsId()
    {
        return 20;
    }

    public static int execInstFlagsSinceVersion()
    {
        return 2;
    }

    public static int execInstFlagsEncodingOffset()
    {
        return 65;
    }

    public static int execInstFlagsEncodingLength()
    {
        return 1;
    }

    public static String execInstFlagsMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short execInstFlagsNullValue()
    {
        return (short)255;
    }

    public static short execInstFlagsMinValue()
    {
        return (short)0;
    }

    public static short execInstFlagsMaxValue()
    {
        return (short)254;
    }

    public short execInstFlags()
    {
        if (parentMessage.actingVersion < 2)
        {
            return (short)255;
        }

        return ((short)(buffer.getByte(offset + 65) & 0xFF));
    }


    public static int receiptTimestampNsId()
    {
        return 14;
    }

    public static int receiptTimestampNsSinceVersion()
    {
        return 0;
    }

    public static int receiptTimestampNsEncodingOffset()
    {
        return 72;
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
        return buffer.getLong(offset + 72, BYTE_ORDER);
    }


    public static int clOrdIdId()
    {
        return 15;
    }

    public static int clOrdIdSinceVersion()
    {
        return 0;
    }

    public static int clOrdIdEncodingOffset()
    {
        return 80;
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

        final int pos = offset + 80 + (index * 1);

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

        buffer.getBytes(offset + 80, dst, dstOffset, length);

        return length;
    }

    public String clOrdId()
    {
        final byte[] dst = new byte[64];
        buffer.getBytes(offset + 80, dst, 0, 64);

        int end = 0;
        for (; end < 64 && dst[end] != 0; ++end);

        return new String(dst, 0, end, java.nio.charset.StandardCharsets.US_ASCII);
    }


    public int getClOrdId(final Appendable value)
    {
        for (int i = 0; i < 64; ++i)
        {
            final int c = buffer.getByte(offset + 80 + i) & 0xFF;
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


    public static int pegTypeId()
    {
        return 16;
    }

    public static int pegTypeSinceVersion()
    {
        return 0;
    }

    public static int pegTypeEncodingOffset()
    {
        return 144;
    }

    public static int pegTypeEncodingLength()
    {
        return 1;
    }

    public static String pegTypeMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short pegTypeNullValue()
    {
        return (short)255;
    }

    public static short pegTypeMinValue()
    {
        return (short)0;
    }

    public static short pegTypeMaxValue()
    {
        return (short)254;
    }

    public short pegType()
    {
        return ((short)(buffer.getByte(offset + 144) & 0xFF));
    }


    public static int pegOffsetId()
    {
        return 17;
    }

    public static int pegOffsetSinceVersion()
    {
        return 0;
    }

    public static int pegOffsetEncodingOffset()
    {
        return 148;
    }

    public static int pegOffsetEncodingLength()
    {
        return 4;
    }

    public static String pegOffsetMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static int pegOffsetNullValue()
    {
        return -2147483648;
    }

    public static int pegOffsetMinValue()
    {
        return -2147483647;
    }

    public static int pegOffsetMaxValue()
    {
        return 2147483647;
    }

    public int pegOffset()
    {
        return buffer.getInt(offset + 148, BYTE_ORDER);
    }


    public static int pegLimitPriceId()
    {
        return 18;
    }

    public static int pegLimitPriceSinceVersion()
    {
        return 0;
    }

    public static int pegLimitPriceEncodingOffset()
    {
        return 152;
    }

    public static int pegLimitPriceEncodingLength()
    {
        return 8;
    }

    public static String pegLimitPriceMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long pegLimitPriceNullValue()
    {
        return -9223372036854775808L;
    }

    public static long pegLimitPriceMinValue()
    {
        return -9223372036854775807L;
    }

    public static long pegLimitPriceMaxValue()
    {
        return 9223372036854775807L;
    }

    public long pegLimitPrice()
    {
        return buffer.getLong(offset + 152, BYTE_ORDER);
    }


    public static int participantIdId()
    {
        return 19;
    }

    public static int participantIdSinceVersion()
    {
        return 2;
    }

    public static int participantIdEncodingOffset()
    {
        return 160;
    }

    public static int participantIdEncodingLength()
    {
        return 4;
    }

    public static String participantIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static int participantIdNullValue()
    {
        return -2147483648;
    }

    public static int participantIdMinValue()
    {
        return -2147483647;
    }

    public static int participantIdMaxValue()
    {
        return 2147483647;
    }

    public int participantId()
    {
        if (parentMessage.actingVersion < 2)
        {
            return -2147483648;
        }

        return buffer.getInt(offset + 160, BYTE_ORDER);
    }


    public String toString()
    {
        if (null == buffer)
        {
            return "";
        }

        final MatchingCommandDecoder decoder = new MatchingCommandDecoder();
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
        builder.append("[MatchingCommand](sbeTemplateId=");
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
        builder.append("instrumentId=");
        builder.append(this.instrumentId());
        builder.append('|');
        builder.append("orderId=");
        builder.append(this.orderId());
        builder.append('|');
        builder.append("side=");
        builder.append(this.side());
        builder.append('|');
        builder.append("orderType=");
        builder.append(this.orderType());
        builder.append('|');
        builder.append("accountId=");
        builder.append(this.accountId());
        builder.append('|');
        builder.append("firmId=");
        builder.append(this.firmId());
        builder.append('|');
        builder.append("price=");
        builder.append(this.price());
        builder.append('|');
        builder.append("stopPrice=");
        builder.append(this.stopPrice());
        builder.append('|');
        builder.append("quantity=");
        builder.append(this.quantity());
        builder.append('|');
        builder.append("displayQuantity=");
        builder.append(this.displayQuantity());
        builder.append('|');
        builder.append("minQuantity=");
        builder.append(this.minQuantity());
        builder.append('|');
        builder.append("execInstFlags=");
        builder.append(this.execInstFlags());
        builder.append('|');
        builder.append("receiptTimestampNs=");
        builder.append(this.receiptTimestampNs());
        builder.append('|');
        builder.append("clOrdId=");
        for (int i = 0; i < clOrdIdLength() && this.clOrdId(i) > 0; i++)
        {
            builder.append((char)this.clOrdId(i));
        }
        builder.append('|');
        builder.append("pegType=");
        builder.append(this.pegType());
        builder.append('|');
        builder.append("pegOffset=");
        builder.append(this.pegOffset());
        builder.append('|');
        builder.append("pegLimitPrice=");
        builder.append(this.pegLimitPrice());
        builder.append('|');
        builder.append("participantId=");
        builder.append(this.participantId());

        limit(originalLimit);

        return builder;
    }
    
    public MatchingCommandDecoder sbeSkip()
    {
        sbeRewind();

        return this;
    }
}
