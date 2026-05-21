/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.marketdata.sbe.v1.generated;

import org.agrona.MutableDirectBuffer;


/**
 * Full book snapshot for one instrument
 */
@SuppressWarnings("all")
public final class SnapshotFullRefreshEncoder
{
    public static final int BLOCK_LENGTH = 29;
    public static final int TEMPLATE_ID = 1;
    public static final int SCHEMA_ID = 200;
    public static final int SCHEMA_VERSION = 1;
    public static final String SEMANTIC_VERSION = "1.0";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final SnapshotFullRefreshEncoder parentMessage = this;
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
        return "W";
    }

    public MutableDirectBuffer buffer()
    {
        return buffer;
    }

    public int offset()
    {
        return offset;
    }

    public SnapshotFullRefreshEncoder wrap(final MutableDirectBuffer buffer, final int offset)
    {
        if (buffer != this.buffer)
        {
            this.buffer = buffer;
        }
        this.offset = offset;
        limit(offset + BLOCK_LENGTH);

        return this;
    }

    public SnapshotFullRefreshEncoder wrapAndApplyHeader(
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

    public SnapshotFullRefreshEncoder seqNum(final long value)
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

    public SnapshotFullRefreshEncoder sendTime(final long value)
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

    public SnapshotFullRefreshEncoder instrumentId(final int value)
    {
        buffer.putInt(offset + 16, value, BYTE_ORDER);
        return this;
    }


    public static int lastBookSeqNoId()
    {
        return 4;
    }

    public static int lastBookSeqNoSinceVersion()
    {
        return 0;
    }

    public static int lastBookSeqNoEncodingOffset()
    {
        return 20;
    }

    public static int lastBookSeqNoEncodingLength()
    {
        return 8;
    }

    public static String lastBookSeqNoMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long lastBookSeqNoNullValue()
    {
        return 0xffffffffffffffffL;
    }

    public static long lastBookSeqNoMinValue()
    {
        return 0x0L;
    }

    public static long lastBookSeqNoMaxValue()
    {
        return 0xfffffffffffffffeL;
    }

    public SnapshotFullRefreshEncoder lastBookSeqNo(final long value)
    {
        buffer.putLong(offset + 20, value, BYTE_ORDER);
        return this;
    }


    public static int stateId()
    {
        return 5;
    }

    public static int stateSinceVersion()
    {
        return 0;
    }

    public static int stateEncodingOffset()
    {
        return 28;
    }

    public static int stateEncodingLength()
    {
        return 1;
    }

    public static String stateMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public SnapshotFullRefreshEncoder state(final SecurityState value)
    {
        buffer.putByte(offset + 28, (byte)value.value());
        return this;
    }

    private final BidsEncoder bids = new BidsEncoder(this);

    public static long bidsId()
    {
        return 10;
    }

    public BidsEncoder bidsCount(final int count)
    {
        bids.wrap(buffer, count);
        return bids;
    }

    public static final class BidsEncoder
    {
        public static final int HEADER_SIZE = 4;
        private final SnapshotFullRefreshEncoder parentMessage;
        private MutableDirectBuffer buffer;
        private int count;
        private int index;
        private int offset;
        private int initialLimit;

        BidsEncoder(final SnapshotFullRefreshEncoder parentMessage)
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

        public BidsEncoder next()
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

        public static int levelId()
        {
            return 11;
        }

        public static int levelSinceVersion()
        {
            return 0;
        }

        public static int levelEncodingOffset()
        {
            return 0;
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

        public BidsEncoder level(final short value)
        {
            buffer.putByte(offset + 0, (byte)value);
            return this;
        }


        public static int priceId()
        {
            return 12;
        }

        public static int priceSinceVersion()
        {
            return 0;
        }

        public static int priceEncodingOffset()
        {
            return 1;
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

        public BidsEncoder price(final long value)
        {
            buffer.putLong(offset + 1, value, BYTE_ORDER);
            return this;
        }


        public static int quantityId()
        {
            return 13;
        }

        public static int quantitySinceVersion()
        {
            return 0;
        }

        public static int quantityEncodingOffset()
        {
            return 9;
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

        public BidsEncoder quantity(final long value)
        {
            buffer.putLong(offset + 9, value, BYTE_ORDER);
            return this;
        }


        public static int orderCountId()
        {
            return 14;
        }

        public static int orderCountSinceVersion()
        {
            return 0;
        }

        public static int orderCountEncodingOffset()
        {
            return 17;
        }

        public static int orderCountEncodingLength()
        {
            return 2;
        }

        public static String orderCountMetaAttribute(final MetaAttribute metaAttribute)
        {
            if (MetaAttribute.PRESENCE == metaAttribute)
            {
                return "required";
            }

            return "";
        }

        public static int orderCountNullValue()
        {
            return 65535;
        }

        public static int orderCountMinValue()
        {
            return 0;
        }

        public static int orderCountMaxValue()
        {
            return 65534;
        }

        public BidsEncoder orderCount(final int value)
        {
            buffer.putShort(offset + 17, (short)value, BYTE_ORDER);
            return this;
        }

    }

    private final AsksEncoder asks = new AsksEncoder(this);

    public static long asksId()
    {
        return 20;
    }

    public AsksEncoder asksCount(final int count)
    {
        asks.wrap(buffer, count);
        return asks;
    }

    public static final class AsksEncoder
    {
        public static final int HEADER_SIZE = 4;
        private final SnapshotFullRefreshEncoder parentMessage;
        private MutableDirectBuffer buffer;
        private int count;
        private int index;
        private int offset;
        private int initialLimit;

        AsksEncoder(final SnapshotFullRefreshEncoder parentMessage)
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

        public AsksEncoder next()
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

        public static int levelId()
        {
            return 21;
        }

        public static int levelSinceVersion()
        {
            return 0;
        }

        public static int levelEncodingOffset()
        {
            return 0;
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

        public AsksEncoder level(final short value)
        {
            buffer.putByte(offset + 0, (byte)value);
            return this;
        }


        public static int priceId()
        {
            return 22;
        }

        public static int priceSinceVersion()
        {
            return 0;
        }

        public static int priceEncodingOffset()
        {
            return 1;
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

        public AsksEncoder price(final long value)
        {
            buffer.putLong(offset + 1, value, BYTE_ORDER);
            return this;
        }


        public static int quantityId()
        {
            return 23;
        }

        public static int quantitySinceVersion()
        {
            return 0;
        }

        public static int quantityEncodingOffset()
        {
            return 9;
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

        public AsksEncoder quantity(final long value)
        {
            buffer.putLong(offset + 9, value, BYTE_ORDER);
            return this;
        }


        public static int orderCountId()
        {
            return 24;
        }

        public static int orderCountSinceVersion()
        {
            return 0;
        }

        public static int orderCountEncodingOffset()
        {
            return 17;
        }

        public static int orderCountEncodingLength()
        {
            return 2;
        }

        public static String orderCountMetaAttribute(final MetaAttribute metaAttribute)
        {
            if (MetaAttribute.PRESENCE == metaAttribute)
            {
                return "required";
            }

            return "";
        }

        public static int orderCountNullValue()
        {
            return 65535;
        }

        public static int orderCountMinValue()
        {
            return 0;
        }

        public static int orderCountMaxValue()
        {
            return 65534;
        }

        public AsksEncoder orderCount(final int value)
        {
            buffer.putShort(offset + 17, (short)value, BYTE_ORDER);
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

        final SnapshotFullRefreshDecoder decoder = new SnapshotFullRefreshDecoder();
        decoder.wrap(buffer, offset, BLOCK_LENGTH, SCHEMA_VERSION);

        return decoder.appendTo(builder);
    }
}
