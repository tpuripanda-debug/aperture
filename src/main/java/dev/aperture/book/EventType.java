package dev.aperture.book;

/** Discriminator for {@link OrderEvent}. */
public final class EventType {
    public static final byte ACCEPTED = 1;
    public static final byte REJECTED = 2;
    public static final byte TRADE    = 3;
    public static final byte CANCELED = 4;
    public static final byte REPLACED = 5;

    private EventType() {}

    public static String name(byte t) {
        switch (t) {
            case ACCEPTED: return "ACCEPTED";
            case REJECTED: return "REJECTED";
            case TRADE:    return "TRADE";
            case CANCELED: return "CANCELED";
            case REPLACED: return "REPLACED";
            default:       return "UNKNOWN";
        }
    }
}
