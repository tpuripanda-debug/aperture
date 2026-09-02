package dev.aperture.book;

/** Why the engine refused a command. */
public final class RejectReason {
    public static final byte NONE                 = 0;
    public static final byte DUPLICATE_ORDER_ID   = 1;
    public static final byte UNKNOWN_ORDER_ID     = 2;
    public static final byte PRICE_OUT_OF_RANGE   = 3;
    public static final byte INVALID_QUANTITY     = 4;
    public static final byte BOOK_CAPACITY_FULL   = 5;
    public static final byte FOK_NOT_FILLABLE     = 6;
    public static final byte NO_LIQUIDITY         = 7;
    public static final byte UNKNOWN_ACCOUNT      = 8;

    private RejectReason() {}

    public static String name(byte r) {
        switch (r) {
            case NONE:               return "NONE";
            case DUPLICATE_ORDER_ID: return "DUPLICATE_ORDER_ID";
            case UNKNOWN_ORDER_ID:   return "UNKNOWN_ORDER_ID";
            case PRICE_OUT_OF_RANGE: return "PRICE_OUT_OF_RANGE";
            case INVALID_QUANTITY:   return "INVALID_QUANTITY";
            case BOOK_CAPACITY_FULL: return "BOOK_CAPACITY_FULL";
            case FOK_NOT_FILLABLE:   return "FOK_NOT_FILLABLE";
            case NO_LIQUIDITY:       return "NO_LIQUIDITY";
            case UNKNOWN_ACCOUNT:    return "UNKNOWN_ACCOUNT";
            default:                 return "UNKNOWN(" + r + ")";
        }
    }
}
