/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.marketdata.sbe.v1.generated;

import org.agrona.MutableDirectBuffer;


/**
 * Incremental book change
 */
@SuppressWarnings("all")
public final class IncrementalRefreshEncoder
{
    public static final int BLOCK_LENGTH = 28;
    public static final int TEMPLATE_ID = 2;
    public static final int SCHEMA_ID = 200;
    public static final int SCHEMA_VERSION = 1;
    public static final String SEMANTIC_VERSION = "1.0";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final IncrementalRefreshEncoder parentMessage = this;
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
        return "X";
    }

    public MutableDirectBuffer buffer()
    {
        return buffer;
    }

    public int offset()
    {
        return offset;
    }

    public IncrementalRefreshEncoder wrap(final MutableDirectBuffer buffer, final int offset)
    {
        if (buffer != this.buffer)
        {
            this.buffer = buffer;
        }
        this.offset = offset;
        limit(offset + BLOCK_LENGTH);

        return this;
    }

    public IncrementalRefreshEncoder wrapAndApplyHeader(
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

    public IncrementalRefreshEncoder seqNum(final long value)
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

    public IncrementalRefreshEncoder sendTime(final long value)
    {
        buffer.putLong(offset + 8, value, BYTE_ORDER);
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
        return 16;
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

    public IncrementalRefreshEncoder instrumentId(final int value)
    {
        buffer.putInt(offset + 16, value, BYTE_ORDER);
        return this;
    }


    public static int bookSeqNoId()
    {
        return 4;
    }

    public static int bookSeqNoSinceVersion()
    {
        return 0;
    }

    public static int bookSeqNoEncodingOffset()
    {
        return 20;
    }

    public static int bookSeqNoEncodingLength()
    {
        return 8;
    }

    public static String bookSeqNoMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long bookSeqNoNullValue()
    {
        return 0xffffffffffffffffL;
    }

    public static long bookSeqNoMinValue()
    {
        return 0x0L;
    }

    public static long bookSeqNoMaxValue()
    {
        return 0xfffffffffffffffeL;
    }

    public IncrementalRefreshEncoder bookSeqNo(final long value)
    {
        buffer.putLong(offset + 20, value, BYTE_ORDER);
        return this;
    }


    private final EntriesEncoder entries = new EntriesEncoder(this);

    public static long entriesId()
    {
        return 30;
    }

    public EntriesEncoder entriesCount(final int count)
    {
        entries.wrap(buffer, count);
        return entries;
    }

    public static final class EntriesEncoder
    {
        public static final int HEADER_SIZE = 4;
        private final IncrementalRefreshEncoder parentMessage;
        private MutableDirectBuffer buffer;
        private int count;
        private int index;
        private int offset;
        private int initialLimit;

        EntriesEncoder(final IncrementalRefreshEncoder parentMessage)
        {
            this.parentMessage = parentMessage;
        }

        public void wrap(final MutableDirectBuffer buffer, final int count)
        {
            if (count < 0 || count > 65534)
            {
                throw new IllegalArgumentException("count outside allowed range: count=" + count);
            }

            if (buffer != this.buffer)
            {
                this.buffer = buffer;
            }

            index = 0;
            this.count = count;
            final int limit = parentMessage.limit();
            initialLimit = limit;
            parentMessage.limit(limit + HEADER_SIZE);
            buffer.putShort(limit + 0, (short)19, BYTE_ORDER);
            buffer.putShort(limit + 2, (short)count, BYTE_ORDER);
        }

        public EntriesEncoder next()
        {
            if (index >= count)
            {
                throw new java.util.NoSuchElementException();
            }

            offset = parentMessage.limit();
            parentMessage.limit(offset + sbeBlockLength());
            ++index;

            return this;
        }

        public int resetCountToIndex()
        {
            count = index;
            buffer.putShort(initialLimit + 2, (short)count, BYTE_ORDER);

            return count;
        }

        public static int countMinValue()
        {
            return 0;
        }

        public static int countMaxValue()
        {
            return 65534;
        }

        public static int sbeHeaderSize()
        {
            return HEADER_SIZE;
        }

        public static int sbeBlockLength()
        {
            return 19;
        }

        public static int sideId()
        {
            return 31;
        }

        public static int sideSinceVersion()
        {
            return 0;
        }

        public static int sideEncodingOffset()
        {
            return 0;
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

        public EntriesEncoder side(final Side value)
        {
            buffer.putByte(offset + 0, (byte)value.value());
            return this;
        }

        public static int actionId()
        {
            return 32;
        }

        public static int actionSinceVersion()
        {
            return 0;
        }

        public static int actionEncodingOffset()
        {
            return 1;
        }

        public static int actionEncodingLength()
        {
            return 1;
        }

        public static String actionMetaAttribute(final MetaAttribute metaAttribute)
        {
            if (MetaAttribute.PRESENCE == metaAttribute)
            {
                return "required";
            }

            return "";
        }

        public EntriesEncoder action(final UpdateAction value)
        {
            buffer.putByte(offset + 1, (byte)value.value());
            return this;
        }

        public static int levelId()
        {
            return 33;
        }

        public static int levelSinceVersion()
        {
            return 0;
        }

        public static int levelEncodingOffset()
        {
            return 2;
        }

        public static int levelEncodingLength()
        {
            return 1;
        }

        public static String levelMetaAttribute(final MetaAttribute metaAttribute)
        {
            if (MetaAttribute.PRESENCE == metaAttribute)
            {
                return "required";
            }

            return "";
        }

        public static short levelNullValue()
        {
            return (short)255;
        }

        public static short levelMinValue()
        {
            return (short)0;
        }

        public static short levelMaxValue()
        {
            return (short)254;
        }

        public EntriesEncoder level(final short value)
        {
            buffer.putByte(offset + 2, (byte)value);
            return this;
        }


        public static int priceId()
        {
            return 34;
        }

        public static int priceSinceVersion()
        {
            return 0;
        }

        public static int priceEncodingOffset()
        {
            return 3;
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

        public EntriesEncoder price(final long value)
        {
            buffer.putLong(offset + 3, value, BYTE_ORDER);
            return this;
        }


        public static int quantityId()
        {
            return 35;
        }

        public static int quantitySinceVersion()
        {
            return 0;
        }

        public static int quantityEncodingOffset()
        {
            return 11;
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

        public EntriesEncoder quantity(final long value)
        {
            buffer.putLong(offset + 11, value, BYTE_ORDER);
            return this;
        }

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

        final IncrementalRefreshDecoder decoder = new IncrementalRefreshDecoder();
        decoder.wrap(buffer, offset, BLOCK_LENGTH, SCHEMA_VERSION);

        return decoder.appendTo(builder);
    }
}
