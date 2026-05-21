/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.marketdata.sbe.v1.generated;

import org.agrona.DirectBuffer;


/**
 * Incremental book change
 */
@SuppressWarnings("all")
public final class IncrementalRefreshDecoder
{
    public static final int BLOCK_LENGTH = 28;
    public static final int TEMPLATE_ID = 2;
    public static final int SCHEMA_ID = 200;
    public static final int SCHEMA_VERSION = 1;
    public static final String SEMANTIC_VERSION = "1.0";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final IncrementalRefreshDecoder parentMessage = this;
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
        return "X";
    }

    public DirectBuffer buffer()
    {
        return buffer;
    }

    public int offset()
    {
        return offset;
    }

    public IncrementalRefreshDecoder wrap(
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

    public IncrementalRefreshDecoder wrapAndApplyHeader(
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

    public IncrementalRefreshDecoder sbeRewind()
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

    public long seqNum()
    {
        return buffer.getLong(offset + 0, BYTE_ORDER);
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

    public long sendTime()
    {
        return buffer.getLong(offset + 8, BYTE_ORDER);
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

    public int instrumentId()
    {
        return buffer.getInt(offset + 16, BYTE_ORDER);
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

    public long bookSeqNo()
    {
        return buffer.getLong(offset + 20, BYTE_ORDER);
    }


    private final EntriesDecoder entries = new EntriesDecoder(this);

    public static long entriesDecoderId()
    {
        return 30;
    }

    public static int entriesDecoderSinceVersion()
    {
        return 0;
    }

    public EntriesDecoder entries()
    {
        entries.wrap(buffer);
        return entries;
    }

    public static final class EntriesDecoder
        implements Iterable<EntriesDecoder>, java.util.Iterator<EntriesDecoder>
    {
        public static final int HEADER_SIZE = 4;
        private final IncrementalRefreshDecoder parentMessage;
        private DirectBuffer buffer;
        private int count;
        private int index;
        private int offset;
        private int blockLength;

        EntriesDecoder(final IncrementalRefreshDecoder parentMessage)
        {
            this.parentMessage = parentMessage;
        }

        public void wrap(final DirectBuffer buffer)
        {
            if (buffer != this.buffer)
            {
                this.buffer = buffer;
            }

            index = 0;
            final int limit = parentMessage.limit();
            parentMessage.limit(limit + HEADER_SIZE);
            blockLength = (buffer.getShort(limit + 0, BYTE_ORDER) & 0xFFFF);
            count = (buffer.getShort(limit + 2, BYTE_ORDER) & 0xFFFF);
        }

        public EntriesDecoder next()
        {
            if (index >= count)
            {
                throw new java.util.NoSuchElementException();
            }

            offset = parentMessage.limit();
            parentMessage.limit(offset + blockLength);
            ++index;

            return this;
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

        public int actingBlockLength()
        {
            return blockLength;
        }

        public int actingVersion()
        {
            return parentMessage.actingVersion;
        }

        public int count()
        {
            return count;
        }

        public java.util.Iterator<EntriesDecoder> iterator()
        {
            return this;
        }

        public void remove()
        {
            throw new UnsupportedOperationException();
        }

        public boolean hasNext()
        {
            return index < count;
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

        public short sideRaw()
        {
            return ((short)(buffer.getByte(offset + 0) & 0xFF));
        }

        public Side side()
        {
            return Side.get(((short)(buffer.getByte(offset + 0) & 0xFF)));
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

        public short actionRaw()
        {
            return ((short)(buffer.getByte(offset + 1) & 0xFF));
        }

        public UpdateAction action()
        {
            return UpdateAction.get(((short)(buffer.getByte(offset + 1) & 0xFF)));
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

        public short level()
        {
            return ((short)(buffer.getByte(offset + 2) & 0xFF));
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

        public long price()
        {
            return buffer.getLong(offset + 3, BYTE_ORDER);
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

        public long quantity()
        {
            return buffer.getLong(offset + 11, BYTE_ORDER);
        }


        public StringBuilder appendTo(final StringBuilder builder)
        {
            if (null == buffer)
            {
                return builder;
            }

            builder.append('(');
            builder.append("side=");
            builder.append(this.side());
            builder.append('|');
            builder.append("action=");
            builder.append(this.action());
            builder.append('|');
            builder.append("level=");
            builder.append(this.level());
            builder.append('|');
            builder.append("price=");
            builder.append(this.price());
            builder.append('|');
            builder.append("quantity=");
            builder.append(this.quantity());
            builder.append(')');

            return builder;
        }
        
        public EntriesDecoder sbeSkip()
        {

            return this;
        }
    }

    public String toString()
    {
        if (null == buffer)
        {
            return "";
        }

        final IncrementalRefreshDecoder decoder = new IncrementalRefreshDecoder();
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
        builder.append("[IncrementalRefresh](sbeTemplateId=");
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
        builder.append("seqNum=");
        builder.append(this.seqNum());
        builder.append('|');
        builder.append("sendTime=");
        builder.append(this.sendTime());
        builder.append('|');
        builder.append("instrumentId=");
        builder.append(this.instrumentId());
        builder.append('|');
        builder.append("bookSeqNo=");
        builder.append(this.bookSeqNo());
        builder.append('|');
        builder.append("entries=[");
        final int entriesOriginalOffset = entries.offset;
        final int entriesOriginalIndex = entries.index;
        final EntriesDecoder entries = this.entries();
        if (entries.count() > 0)
        {
            while (entries.hasNext())
            {
                entries.next().appendTo(builder);
                builder.append(',');
            }
            builder.setLength(builder.length() - 1);
        }
        entries.offset = entriesOriginalOffset;
        entries.index = entriesOriginalIndex;
        builder.append(']');

        limit(originalLimit);

        return builder;
    }
    
    public IncrementalRefreshDecoder sbeSkip()
    {
        sbeRewind();
        EntriesDecoder entries = this.entries();
        if (entries.count() > 0)
        {
            while (entries.hasNext())
            {
                entries.next();
                entries.sbeSkip();
            }
        }

        return this;
    }
}
