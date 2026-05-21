/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.transport.codec.sbe.generated;

import org.agrona.MutableDirectBuffer;


/**
 * Bust or correction event for Feature 022
 */
@SuppressWarnings("all")
public final class BustCorrectionEventEncoder
{
    public static final int BLOCK_LENGTH = 176;
    public static final int TEMPLATE_ID = 9;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 2;
    public static final String SEMANTIC_VERSION = "1.1";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final BustCorrectionEventEncoder parentMessage = this;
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

    public BustCorrectionEventEncoder wrap(final MutableDirectBuffer buffer, final int offset)
    {
        if (buffer != this.buffer)
        {
            this.buffer = buffer;
        }
        this.offset = offset;
        limit(offset + BLOCK_LENGTH);

        return this;
    }

    public BustCorrectionEventEncoder wrapAndApplyHeader(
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

    public BustCorrectionEventEncoder eventType(final short value)
    {
        buffer.putByte(offset + 0, (byte)value);
        return this;
    }


    public static int correctionTypeId()
    {
        return 2;
    }

    public static int correctionTypeSinceVersion()
    {
        return 0;
    }

    public static int correctionTypeEncodingOffset()
    {
        return 1;
    }

    public static int correctionTypeEncodingLength()
    {
        return 1;
    }

    public static String correctionTypeMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short correctionTypeNullValue()
    {
        return (short)255;
    }

    public static short correctionTypeMinValue()
    {
        return (short)0;
    }

    public static short correctionTypeMaxValue()
    {
        return (short)254;
    }

    public BustCorrectionEventEncoder correctionType(final short value)
    {
        buffer.putByte(offset + 1, (byte)value);
        return this;
    }


    public static int sessionIdId()
    {
        return 3;
    }

    public static int sessionIdSinceVersion()
    {
        return 0;
    }

    public static int sessionIdEncodingOffset()
    {
        return 2;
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

    public BustCorrectionEventEncoder sessionId(final int value)
    {
        buffer.putShort(offset + 2, (short)value, BYTE_ORDER);
        return this;
    }


    public static int instrumentIdId()
    {
        return 4;
    }

    public static int instrumentIdSinceVersion()
    {
        return 0;
    }

    public static int instrumentIdEncodingOffset()
    {
        return 4;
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

    public BustCorrectionEventEncoder instrumentId(final int value)
    {
        buffer.putInt(offset + 4, value, BYTE_ORDER);
        return this;
    }


    public static int fillIdentityId()
    {
        return 5;
    }

    public static int fillIdentitySinceVersion()
    {
        return 0;
    }

    public static int fillIdentityEncodingOffset()
    {
        return 8;
    }

    public static int fillIdentityEncodingLength()
    {
        return 8;
    }

    public static String fillIdentityMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long fillIdentityNullValue()
    {
        return -9223372036854775808L;
    }

    public static long fillIdentityMinValue()
    {
        return -9223372036854775807L;
    }

    public static long fillIdentityMaxValue()
    {
        return 9223372036854775807L;
    }

    public BustCorrectionEventEncoder fillIdentity(final long value)
    {
        buffer.putLong(offset + 8, value, BYTE_ORDER);
        return this;
    }


    public static int correctedFillIdentityId()
    {
        return 6;
    }

    public static int correctedFillIdentitySinceVersion()
    {
        return 0;
    }

    public static int correctedFillIdentityEncodingOffset()
    {
        return 16;
    }

    public static int correctedFillIdentityEncodingLength()
    {
        return 8;
    }

    public static String correctedFillIdentityMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long correctedFillIdentityNullValue()
    {
        return -9223372036854775808L;
    }

    public static long correctedFillIdentityMinValue()
    {
        return -9223372036854775807L;
    }

    public static long correctedFillIdentityMaxValue()
    {
        return 9223372036854775807L;
    }

    public BustCorrectionEventEncoder correctedFillIdentity(final long value)
    {
        buffer.putLong(offset + 16, value, BYTE_ORDER);
        return this;
    }


    public static int buyOrderIdId()
    {
        return 7;
    }

    public static int buyOrderIdSinceVersion()
    {
        return 0;
    }

    public static int buyOrderIdEncodingOffset()
    {
        return 24;
    }

    public static int buyOrderIdEncodingLength()
    {
        return 8;
    }

    public static String buyOrderIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long buyOrderIdNullValue()
    {
        return -9223372036854775808L;
    }

    public static long buyOrderIdMinValue()
    {
        return -9223372036854775807L;
    }

    public static long buyOrderIdMaxValue()
    {
        return 9223372036854775807L;
    }

    public BustCorrectionEventEncoder buyOrderId(final long value)
    {
        buffer.putLong(offset + 24, value, BYTE_ORDER);
        return this;
    }


    public static int sellOrderIdId()
    {
        return 8;
    }

    public static int sellOrderIdSinceVersion()
    {
        return 0;
    }

    public static int sellOrderIdEncodingOffset()
    {
        return 32;
    }

    public static int sellOrderIdEncodingLength()
    {
        return 8;
    }

    public static String sellOrderIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long sellOrderIdNullValue()
    {
        return -9223372036854775808L;
    }

    public static long sellOrderIdMinValue()
    {
        return -9223372036854775807L;
    }

    public static long sellOrderIdMaxValue()
    {
        return 9223372036854775807L;
    }

    public BustCorrectionEventEncoder sellOrderId(final long value)
    {
        buffer.putLong(offset + 32, value, BYTE_ORDER);
        return this;
    }


    public static int buyCumQtyId()
    {
        return 9;
    }

    public static int buyCumQtySinceVersion()
    {
        return 0;
    }

    public static int buyCumQtyEncodingOffset()
    {
        return 40;
    }

    public static int buyCumQtyEncodingLength()
    {
        return 8;
    }

    public static String buyCumQtyMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long buyCumQtyNullValue()
    {
        return -9223372036854775808L;
    }

    public static long buyCumQtyMinValue()
    {
        return -9223372036854775807L;
    }

    public static long buyCumQtyMaxValue()
    {
        return 9223372036854775807L;
    }

    public BustCorrectionEventEncoder buyCumQty(final long value)
    {
        buffer.putLong(offset + 40, value, BYTE_ORDER);
        return this;
    }


    public static int sellCumQtyId()
    {
        return 10;
    }

    public static int sellCumQtySinceVersion()
    {
        return 0;
    }

    public static int sellCumQtyEncodingOffset()
    {
        return 48;
    }

    public static int sellCumQtyEncodingLength()
    {
        return 8;
    }

    public static String sellCumQtyMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long sellCumQtyNullValue()
    {
        return -9223372036854775808L;
    }

    public static long sellCumQtyMinValue()
    {
        return -9223372036854775807L;
    }

    public static long sellCumQtyMaxValue()
    {
        return 9223372036854775807L;
    }

    public BustCorrectionEventEncoder sellCumQty(final long value)
    {
        buffer.putLong(offset + 48, value, BYTE_ORDER);
        return this;
    }


    public static int buyLeavesQtyId()
    {
        return 11;
    }

    public static int buyLeavesQtySinceVersion()
    {
        return 0;
    }

    public static int buyLeavesQtyEncodingOffset()
    {
        return 56;
    }

    public static int buyLeavesQtyEncodingLength()
    {
        return 8;
    }

    public static String buyLeavesQtyMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long buyLeavesQtyNullValue()
    {
        return -9223372036854775808L;
    }

    public static long buyLeavesQtyMinValue()
    {
        return -9223372036854775807L;
    }

    public static long buyLeavesQtyMaxValue()
    {
        return 9223372036854775807L;
    }

    public BustCorrectionEventEncoder buyLeavesQty(final long value)
    {
        buffer.putLong(offset + 56, value, BYTE_ORDER);
        return this;
    }


    public static int sellLeavesQtyId()
    {
        return 12;
    }

    public static int sellLeavesQtySinceVersion()
    {
        return 0;
    }

    public static int sellLeavesQtyEncodingOffset()
    {
        return 64;
    }

    public static int sellLeavesQtyEncodingLength()
    {
        return 8;
    }

    public static String sellLeavesQtyMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long sellLeavesQtyNullValue()
    {
        return -9223372036854775808L;
    }

    public static long sellLeavesQtyMinValue()
    {
        return -9223372036854775807L;
    }

    public static long sellLeavesQtyMaxValue()
    {
        return 9223372036854775807L;
    }

    public BustCorrectionEventEncoder sellLeavesQty(final long value)
    {
        buffer.putLong(offset + 64, value, BYTE_ORDER);
        return this;
    }


    public static int buyCumNotionalId()
    {
        return 13;
    }

    public static int buyCumNotionalSinceVersion()
    {
        return 0;
    }

    public static int buyCumNotionalEncodingOffset()
    {
        return 72;
    }

    public static int buyCumNotionalEncodingLength()
    {
        return 8;
    }

    public static String buyCumNotionalMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long buyCumNotionalNullValue()
    {
        return -9223372036854775808L;
    }

    public static long buyCumNotionalMinValue()
    {
        return -9223372036854775807L;
    }

    public static long buyCumNotionalMaxValue()
    {
        return 9223372036854775807L;
    }

    public BustCorrectionEventEncoder buyCumNotional(final long value)
    {
        buffer.putLong(offset + 72, value, BYTE_ORDER);
        return this;
    }


    public static int sellCumNotionalId()
    {
        return 14;
    }

    public static int sellCumNotionalSinceVersion()
    {
        return 0;
    }

    public static int sellCumNotionalEncodingOffset()
    {
        return 80;
    }

    public static int sellCumNotionalEncodingLength()
    {
        return 8;
    }

    public static String sellCumNotionalMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long sellCumNotionalNullValue()
    {
        return -9223372036854775808L;
    }

    public static long sellCumNotionalMinValue()
    {
        return -9223372036854775807L;
    }

    public static long sellCumNotionalMaxValue()
    {
        return 9223372036854775807L;
    }

    public BustCorrectionEventEncoder sellCumNotional(final long value)
    {
        buffer.putLong(offset + 80, value, BYTE_ORDER);
        return this;
    }


    public static int buyOrdStatusId()
    {
        return 15;
    }

    public static int buyOrdStatusSinceVersion()
    {
        return 0;
    }

    public static int buyOrdStatusEncodingOffset()
    {
        return 88;
    }

    public static int buyOrdStatusEncodingLength()
    {
        return 1;
    }

    public static String buyOrdStatusMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short buyOrdStatusNullValue()
    {
        return (short)255;
    }

    public static short buyOrdStatusMinValue()
    {
        return (short)0;
    }

    public static short buyOrdStatusMaxValue()
    {
        return (short)254;
    }

    public BustCorrectionEventEncoder buyOrdStatus(final short value)
    {
        buffer.putByte(offset + 88, (byte)value);
        return this;
    }


    public static int sellOrdStatusId()
    {
        return 16;
    }

    public static int sellOrdStatusSinceVersion()
    {
        return 0;
    }

    public static int sellOrdStatusEncodingOffset()
    {
        return 89;
    }

    public static int sellOrdStatusEncodingLength()
    {
        return 1;
    }

    public static String sellOrdStatusMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short sellOrdStatusNullValue()
    {
        return (short)255;
    }

    public static short sellOrdStatusMinValue()
    {
        return (short)0;
    }

    public static short sellOrdStatusMaxValue()
    {
        return (short)254;
    }

    public BustCorrectionEventEncoder sellOrdStatus(final short value)
    {
        buffer.putByte(offset + 89, (byte)value);
        return this;
    }


    public static int correctedPriceId()
    {
        return 17;
    }

    public static int correctedPriceSinceVersion()
    {
        return 0;
    }

    public static int correctedPriceEncodingOffset()
    {
        return 96;
    }

    public static int correctedPriceEncodingLength()
    {
        return 8;
    }

    public static String correctedPriceMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long correctedPriceNullValue()
    {
        return -9223372036854775808L;
    }

    public static long correctedPriceMinValue()
    {
        return -9223372036854775807L;
    }

    public static long correctedPriceMaxValue()
    {
        return 9223372036854775807L;
    }

    public BustCorrectionEventEncoder correctedPrice(final long value)
    {
        buffer.putLong(offset + 96, value, BYTE_ORDER);
        return this;
    }


    public static int correctedQuantityId()
    {
        return 18;
    }

    public static int correctedQuantitySinceVersion()
    {
        return 0;
    }

    public static int correctedQuantityEncodingOffset()
    {
        return 104;
    }

    public static int correctedQuantityEncodingLength()
    {
        return 8;
    }

    public static String correctedQuantityMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long correctedQuantityNullValue()
    {
        return -9223372036854775808L;
    }

    public static long correctedQuantityMinValue()
    {
        return -9223372036854775807L;
    }

    public static long correctedQuantityMaxValue()
    {
        return 9223372036854775807L;
    }

    public BustCorrectionEventEncoder correctedQuantity(final long value)
    {
        buffer.putLong(offset + 104, value, BYTE_ORDER);
        return this;
    }


    public static int originalExecIdId()
    {
        return 19;
    }

    public static int originalExecIdSinceVersion()
    {
        return 0;
    }

    public static int originalExecIdEncodingOffset()
    {
        return 112;
    }

    public static int originalExecIdEncodingLength()
    {
        return 64;
    }

    public static String originalExecIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static byte originalExecIdNullValue()
    {
        return (byte)0;
    }

    public static byte originalExecIdMinValue()
    {
        return (byte)32;
    }

    public static byte originalExecIdMaxValue()
    {
        return (byte)126;
    }

    public static int originalExecIdLength()
    {
        return 64;
    }


    public BustCorrectionEventEncoder originalExecId(final int index, final byte value)
    {
        if (index < 0 || index >= 64)
        {
            throw new IndexOutOfBoundsException("index out of range: index=" + index);
        }

        final int pos = offset + 112 + (index * 1);
        buffer.putByte(pos, value);

        return this;
    }

    public static String originalExecIdCharacterEncoding()
    {
        return java.nio.charset.StandardCharsets.US_ASCII.name();
    }

    public BustCorrectionEventEncoder putOriginalExecId(final byte[] src, final int srcOffset)
    {
        final int length = 64;
        if (srcOffset < 0 || srcOffset > (src.length - length))
        {
            throw new IndexOutOfBoundsException("Copy will go out of range: offset=" + srcOffset);
        }

        buffer.putBytes(offset + 112, src, srcOffset, length);

        return this;
    }

    public BustCorrectionEventEncoder originalExecId(final String src)
    {
        final int length = 64;
        final int srcLength = null == src ? 0 : src.length();
        if (srcLength > length)
        {
            throw new IndexOutOfBoundsException("String too large for copy: byte length=" + srcLength);
        }

        buffer.putStringWithoutLengthAscii(offset + 112, src);

        for (int start = srcLength; start < length; ++start)
        {
            buffer.putByte(offset + 112 + start, (byte)0);
        }

        return this;
    }

    public BustCorrectionEventEncoder originalExecId(final CharSequence src)
    {
        final int length = 64;
        final int srcLength = null == src ? 0 : src.length();
        if (srcLength > length)
        {
            throw new IndexOutOfBoundsException("CharSequence too large for copy: byte length=" + srcLength);
        }

        buffer.putStringWithoutLengthAscii(offset + 112, src);

        for (int start = srcLength; start < length; ++start)
        {
            buffer.putByte(offset + 112 + start, (byte)0);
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

        final BustCorrectionEventDecoder decoder = new BustCorrectionEventDecoder();
        decoder.wrap(buffer, offset, BLOCK_LENGTH, SCHEMA_VERSION);

        return decoder.appendTo(builder);
    }
}
