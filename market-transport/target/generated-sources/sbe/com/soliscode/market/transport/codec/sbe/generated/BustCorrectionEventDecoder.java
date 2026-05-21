/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.transport.codec.sbe.generated;

import org.agrona.DirectBuffer;


/**
 * Bust or correction event for Feature 022
 */
@SuppressWarnings("all")
public final class BustCorrectionEventDecoder
{
    public static final int BLOCK_LENGTH = 176;
    public static final int TEMPLATE_ID = 9;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 2;
    public static final String SEMANTIC_VERSION = "1.1";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final BustCorrectionEventDecoder parentMessage = this;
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

    public BustCorrectionEventDecoder wrap(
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

    public BustCorrectionEventDecoder wrapAndApplyHeader(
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

    public BustCorrectionEventDecoder sbeRewind()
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

    public short correctionType()
    {
        return ((short)(buffer.getByte(offset + 1) & 0xFF));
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

    public int sessionId()
    {
        return (buffer.getShort(offset + 2, BYTE_ORDER) & 0xFFFF);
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

    public int instrumentId()
    {
        return buffer.getInt(offset + 4, BYTE_ORDER);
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

    public long fillIdentity()
    {
        return buffer.getLong(offset + 8, BYTE_ORDER);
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

    public long correctedFillIdentity()
    {
        return buffer.getLong(offset + 16, BYTE_ORDER);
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

    public long buyOrderId()
    {
        return buffer.getLong(offset + 24, BYTE_ORDER);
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

    public long sellOrderId()
    {
        return buffer.getLong(offset + 32, BYTE_ORDER);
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

    public long buyCumQty()
    {
        return buffer.getLong(offset + 40, BYTE_ORDER);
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

    public long sellCumQty()
    {
        return buffer.getLong(offset + 48, BYTE_ORDER);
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

    public long buyLeavesQty()
    {
        return buffer.getLong(offset + 56, BYTE_ORDER);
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

    public long sellLeavesQty()
    {
        return buffer.getLong(offset + 64, BYTE_ORDER);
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

    public long buyCumNotional()
    {
        return buffer.getLong(offset + 72, BYTE_ORDER);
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

    public long sellCumNotional()
    {
        return buffer.getLong(offset + 80, BYTE_ORDER);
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

    public short buyOrdStatus()
    {
        return ((short)(buffer.getByte(offset + 88) & 0xFF));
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

    public short sellOrdStatus()
    {
        return ((short)(buffer.getByte(offset + 89) & 0xFF));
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

    public long correctedPrice()
    {
        return buffer.getLong(offset + 96, BYTE_ORDER);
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

    public long correctedQuantity()
    {
        return buffer.getLong(offset + 104, BYTE_ORDER);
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


    public byte originalExecId(final int index)
    {
        if (index < 0 || index >= 64)
        {
            throw new IndexOutOfBoundsException("index out of range: index=" + index);
        }

        final int pos = offset + 112 + (index * 1);

        return buffer.getByte(pos);
    }


    public static String originalExecIdCharacterEncoding()
    {
        return java.nio.charset.StandardCharsets.US_ASCII.name();
    }

    public int getOriginalExecId(final byte[] dst, final int dstOffset)
    {
        final int length = 64;
        if (dstOffset < 0 || dstOffset > (dst.length - length))
        {
            throw new IndexOutOfBoundsException("Copy will go out of range: offset=" + dstOffset);
        }

        buffer.getBytes(offset + 112, dst, dstOffset, length);

        return length;
    }

    public String originalExecId()
    {
        final byte[] dst = new byte[64];
        buffer.getBytes(offset + 112, dst, 0, 64);

        int end = 0;
        for (; end < 64 && dst[end] != 0; ++end);

        return new String(dst, 0, end, java.nio.charset.StandardCharsets.US_ASCII);
    }


    public int getOriginalExecId(final Appendable value)
    {
        for (int i = 0; i < 64; ++i)
        {
            final int c = buffer.getByte(offset + 112 + i) & 0xFF;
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

        final BustCorrectionEventDecoder decoder = new BustCorrectionEventDecoder();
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
        builder.append("[BustCorrectionEvent](sbeTemplateId=");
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
        builder.append("correctionType=");
        builder.append(this.correctionType());
        builder.append('|');
        builder.append("sessionId=");
        builder.append(this.sessionId());
        builder.append('|');
        builder.append("instrumentId=");
        builder.append(this.instrumentId());
        builder.append('|');
        builder.append("fillIdentity=");
        builder.append(this.fillIdentity());
        builder.append('|');
        builder.append("correctedFillIdentity=");
        builder.append(this.correctedFillIdentity());
        builder.append('|');
        builder.append("buyOrderId=");
        builder.append(this.buyOrderId());
        builder.append('|');
        builder.append("sellOrderId=");
        builder.append(this.sellOrderId());
        builder.append('|');
        builder.append("buyCumQty=");
        builder.append(this.buyCumQty());
        builder.append('|');
        builder.append("sellCumQty=");
        builder.append(this.sellCumQty());
        builder.append('|');
        builder.append("buyLeavesQty=");
        builder.append(this.buyLeavesQty());
        builder.append('|');
        builder.append("sellLeavesQty=");
        builder.append(this.sellLeavesQty());
        builder.append('|');
        builder.append("buyCumNotional=");
        builder.append(this.buyCumNotional());
        builder.append('|');
        builder.append("sellCumNotional=");
        builder.append(this.sellCumNotional());
        builder.append('|');
        builder.append("buyOrdStatus=");
        builder.append(this.buyOrdStatus());
        builder.append('|');
        builder.append("sellOrdStatus=");
        builder.append(this.sellOrdStatus());
        builder.append('|');
        builder.append("correctedPrice=");
        builder.append(this.correctedPrice());
        builder.append('|');
        builder.append("correctedQuantity=");
        builder.append(this.correctedQuantity());
        builder.append('|');
        builder.append("originalExecId=");
        for (int i = 0; i < originalExecIdLength() && this.originalExecId(i) > 0; i++)
        {
            builder.append((char)this.originalExecId(i));
        }

        limit(originalLimit);

        return builder;
    }
    
    public BustCorrectionEventDecoder sbeSkip()
    {
        sbeRewind();

        return this;
    }
}
