/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.marketdata.sbe.v1.generated;

@SuppressWarnings("all")
public enum SystemEventCode
{
    SESSION_START(1),

    SESSION_END(2),

    MARKET_OPEN(3),

    MARKET_CLOSE(4),

    MARKET_STATE_CHANGE(5),

    /**
     * To be used to represent not present or null.
     */
    NULL_VAL(65535);

    private final int value;

    SystemEventCode(final int value)
    {
        this.value = value;
    }

    /**
     * The raw encoded value in the Java type representation.
     *
     * @return the raw value encoded.
     */
    public int value()
    {
        return value;
    }

    /**
     * Lookup the enum value representing the value.
     *
     * @param value encoded to be looked up.
     * @return the enum value representing the value.
     */
    public static SystemEventCode get(final int value)
    {
        switch (value)
        {
            case 1: return SESSION_START;
            case 2: return SESSION_END;
            case 3: return MARKET_OPEN;
            case 4: return MARKET_CLOSE;
            case 5: return MARKET_STATE_CHANGE;
            case 65535: return NULL_VAL;
        }

        throw new IllegalArgumentException("Unknown value: " + value);
    }
}
