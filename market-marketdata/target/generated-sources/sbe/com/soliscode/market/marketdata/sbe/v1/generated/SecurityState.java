/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.marketdata.sbe.v1.generated;

@SuppressWarnings("all")
public enum SecurityState
{
    TRADING((short)0),

    HALTED((short)1),

    SUSPENDED((short)2),

    AUCTION_PREOPEN((short)3),

    AUCTION_OPENING((short)4),

    AUCTION_CLOSING((short)5),

    CLOSED((short)6),

    /**
     * To be used to represent not present or null.
     */
    NULL_VAL((short)255);

    private final short value;

    SecurityState(final short value)
    {
        this.value = value;
    }

    /**
     * The raw encoded value in the Java type representation.
     *
     * @return the raw value encoded.
     */
    public short value()
    {
        return value;
    }

    /**
     * Lookup the enum value representing the value.
     *
     * @param value encoded to be looked up.
     * @return the enum value representing the value.
     */
    public static SecurityState get(final short value)
    {
        switch (value)
        {
            case 0: return TRADING;
            case 1: return HALTED;
            case 2: return SUSPENDED;
            case 3: return AUCTION_PREOPEN;
            case 4: return AUCTION_OPENING;
            case 5: return AUCTION_CLOSING;
            case 6: return CLOSED;
            case 255: return NULL_VAL;
        }

        throw new IllegalArgumentException("Unknown value: " + value);
    }
}
