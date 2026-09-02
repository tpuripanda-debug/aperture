package dev.aperture.book;

/**
 * Per-account cash and share ledger, held as two primitive arrays indexed by
 * account id.
 *
 * <p>This exists to make the conservation property testable: a trade is a pure
 * transfer, so {@code sum(cash)} and {@code sum(shares)} over all accounts must be
 * exactly what they were before, for any sequence of orders. Both are {@code long}
 * and cash is in the same integer minor units as price times quantity, so there is
 * no floating point and no rounding to hide a leak behind.
 *
 * <p>Accounts may go cash- or share-negative. Aperture is a matching engine, not a
 * risk system: credit and short-sale checks are a pre-trade concern that belongs in
 * front of the book, and adding them here would only make the conservation property
 * weaker by refusing the interesting cases.
 */
public final class Accounts {

    private final long[] cash;
    private final long[] shares;

    public Accounts(int count) {
        this.cash = new long[count];
        this.shares = new long[count];
    }

    public int count() {
        return cash.length;
    }

    public void endow(int account, long cashAmount, long shareAmount) {
        cash[account] = cashAmount;
        shares[account] = shareAmount;
    }

    public void endowAll(long cashAmount, long shareAmount) {
        java.util.Arrays.fill(cash, cashAmount);
        java.util.Arrays.fill(shares, shareAmount);
    }

    public long cash(int account) {
        return cash[account];
    }

    public long shares(int account) {
        return shares[account];
    }

    /** Buyer pays {@code price * qty} and receives {@code qty} shares. Allocation-free. */
    public void settle(int buyer, int seller, int price, long qty) {
        long notional = (long) price * qty;
        cash[buyer] -= notional;
        cash[seller] += notional;
        shares[buyer] += qty;
        shares[seller] -= qty;
    }

    public long totalCash() {
        long t = 0;
        for (int i = 0; i < cash.length; i++) t += cash[i];
        return t;
    }

    public long totalShares() {
        long t = 0;
        for (int i = 0; i < shares.length; i++) t += shares[i];
        return t;
    }

    public void reset() {
        java.util.Arrays.fill(cash, 0L);
        java.util.Arrays.fill(shares, 0L);
    }
}
