/* Generated SBE (Simple Binary Encoding) message codec. */
package com.soliscode.market.marketdata.sbe.v1.generated;

@SuppressWarnings("all")
public enum UpdateAction
{
    NEW((short)0),

    CHANGE((short)1),

    DELETE((short)2),

    /**
     * To be used to represent not present or null.
     */
    NULL_VAL((short)255);

    private final short value;

    UpdateAction(final short value)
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
    public static UpdateAction get(final short value)
    {
        switch (value)
        {
            case 0: return NEW;
            case 1: return CHANGE;
            case 2: return DELETE;
            case 255: return NULL_VAL;
        }

        throw new IllegalArgumentException("Unknown value: " + value);
    }
}
