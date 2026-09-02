package dev.aperture.book;

/**
 * Time in force.
 *
 * <ul>
 *   <li>{@link #GTC} rests any unfilled remainder on the book.</li>
 *   <li>{@link #IOC} fills what it can immediately and cancels the remainder.</li>
 *   <li>{@link #FOK} fills completely or does nothing at all (checked before any mutation).</li>
 * </ul>
 */
public final class TimeInForce {
    public static final byte GTC = 0;
    public static final byte IOC = 1;
    public static final byte FOK = 2;

    private TimeInForce() {}

    public static String name(byte t) {
        switch (t) {
            case GTC: return "GTC";
            case IOC: return "IOC";
            default:  return "FOK";
        }
    }
}
