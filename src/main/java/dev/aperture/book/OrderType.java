package dev.aperture.book;

/** Order type constants. Byte-valued for the same reason as {@link Side}. */
public final class OrderType {
    public static final byte LIMIT  = 0;
    public static final byte MARKET = 1;

    private OrderType() {}

    public static String name(byte t) {
        return t == LIMIT ? "LIMIT" : "MARKET";
    }
}
