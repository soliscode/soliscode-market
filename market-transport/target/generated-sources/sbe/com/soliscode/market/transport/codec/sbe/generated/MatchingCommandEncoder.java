/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.transport.codec.sbe.generated;

import org.agrona.MutableDirectBuffer;


/**
 * Command from session layer to matching layer
 */
@SuppressWarnings("all")
public final class MatchingCommandEncoder
{
    public static final int BLOCK_LENGTH = 164;
    public static final int TEMPLATE_ID = 1;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 2;
    public static final String SEMANTIC_VERSION = "1.1";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final MatchingCommandEncoder parentMessage = this;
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

    public MatchingCommandEncoder wrap(final MutableDirectBuffer buffer, final int offset)
    {
        if (buffer != this.buffer)
        {
            this.buffer = buffer;
        }
        this.offset = offset;
        limit(offset + BLOCK_LENGTH);

        return this;
    }

    public MatchingCommandEncoder wrapAndApplyHeader(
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

    public MatchingCommandEncoder commandType(final short value)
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

    public MatchingCommandEncoder sessionId(final int value)
    {
        buffer.putShort(offset + 1, (short)value, BYTE_ORDER);
        return this;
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

    public MatchingCommandEncoder instrumentId(final int value)
    {
        buffer.putInt(offset + 3, value, BYTE_ORDER);
        return this;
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

    public MatchingCommandEncoder orderId(final long value)
    {
        buffer.putLong(offset + 7, value, BYTE_ORDER);
        return this;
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

    public MatchingCommandEncoder side(final short value)
    {
        buffer.putByte(offset + 15, (byte)value);
        return this;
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

    public MatchingCommandEncoder orderType(final short value)
    {
        buffer.putByte(offset + 16, (byte)value);
        return this;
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

    public MatchingCommandEncoder accountId(final int value)
    {
        buffer.putInt(offset + 17, value, BYTE_ORDER);
        return this;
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

    public MatchingCommandEncoder firmId(final int value)
    {
        buffer.putInt(offset + 21, value, BYTE_ORDER);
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

    public MatchingCommandEncoder price(final long value)
    {
        buffer.putLong(offset + 25, value, BYTE_ORDER);
        return this;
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

    public MatchingCommandEncoder stopPrice(final long value)
    {
        buffer.putLong(offset + 33, value, BYTE_ORDER);
        return this;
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

    public MatchingCommandEncoder quantity(final long value)
    {
        buffer.putLong(offset + 41, value, BYTE_ORDER);
        return this;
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

    public MatchingCommandEncoder displayQuantity(final long value)
    {
        buffer.putLong(offset + 49, value, BYTE_ORDER);
        return this;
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

    public MatchingCommandEncoder minQuantity(final long value)
    {
        buffer.putLong(offset + 57, value, BYTE_ORDER);
        return this;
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

    public MatchingCommandEncoder execInstFlags(final short value)
    {
        buffer.putByte(offset + 65, (byte)value);
        return this;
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

    public MatchingCommandEncoder receiptTimestampNs(final long value)
    {
        buffer.putLong(offset + 72, value, BYTE_ORDER);
        return this;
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


    public MatchingCommandEncoder clOrdId(final int index, final byte value)
    {
        if (index < 0 || index >= 64)
        {
            throw new IndexOutOfBoundsException("index out of range: index=" + index);
        }

        final int pos = offset + 80 + (index * 1);
        buffer.putByte(pos, value);

        return this;
    }

    public static String clOrdIdCharacterEncoding()
    {
        return java.nio.charset.StandardCharsets.US_ASCII.name();
    }

    public MatchingCommandEncoder putClOrdId(final byte[] src, final int srcOffset)
    {
        final int length = 64;
        if (srcOffset < 0 || srcOffset > (src.length - length))
        {
            throw new IndexOutOfBoundsException("Copy will go out of range: offset=" + srcOffset);
        }

        buffer.putBytes(offset + 80, src, srcOffset, length);

        return this;
    }

    public MatchingCommandEncoder clOrdId(final String src)
    {
        final int length = 64;
        final int srcLength = null == src ? 0 : src.length();
        if (srcLength > length)
        {
            throw new IndexOutOfBoundsException("String too large for copy: byte length=" + srcLength);
        }

        buffer.putStringWithoutLengthAscii(offset + 80, src);

        for (int start = srcLength; start < length; ++start)
        {
            buffer.putByte(offset + 80 + start, (byte)0);
        }

        return this;
    }

    public MatchingCommandEncoder clOrdId(final CharSequence src)
    {
        final int length = 64;
        final int srcLength = null == src ? 0 : src.length();
        if (srcLength > length)
        {
            throw new IndexOutOfBoundsException("CharSequence too large for copy: byte length=" + srcLength);
        }

        buffer.putStringWithoutLengthAscii(offset + 80, src);

        for (int start = srcLength; start < length; ++start)
        {
            buffer.putByte(offset + 80 + start, (byte)0);
        }

        return this;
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

    public MatchingCommandEncoder pegType(final short value)
    {
        buffer.putByte(offset + 144, (byte)value);
        return this;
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

    public MatchingCommandEncoder pegOffset(final int value)
    {
        buffer.putInt(offset + 148, value, BYTE_ORDER);
        return this;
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

    public MatchingCommandEncoder pegLimitPrice(final long value)
    {
        buffer.putLong(offset + 152, value, BYTE_ORDER);
        return this;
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

    public MatchingCommandEncoder participantId(final int value)
    {
        buffer.putInt(offset + 160, value, BYTE_ORDER);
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

        final MatchingCommandDecoder decoder = new MatchingCommandDecoder();
        decoder.wrap(buffer, offset, BLOCK_LENGTH, SCHEMA_VERSION);

        return decoder.appendTo(builder);
    }
}
