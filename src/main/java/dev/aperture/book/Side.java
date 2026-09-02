package dev.aperture.book;

/**
 * Side is a {@code byte} rather than an enum: enum values would force a reference
 * load and (in switch position) an ordinal table lookup on the match path.
 */
public final class Side {
    public static final byte BUY  = 0;
    public static final byte SELL = 1;

    private Side() {}

    public static byte opposite(byte side) {
        return (byte) (side ^ 1);
    }

    public static String name(byte side) {
        return side == BUY ? "BUY" : "SELL";
    }
}
