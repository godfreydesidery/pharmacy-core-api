package tz.co.pharmacy.platform.kernel;

import java.math.BigDecimal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

/**
 * What a save allowed but a person should see (the owner's decision of 6 Dec 2026: a price below
 * the medicine's cost is allowed, and the save says so). The edge opens a list for the request's
 * thread and clears it when the request ends; a service adds to it; the success answer carries it
 * as {@code warnings} (absent when empty). Outside a request nothing is kept.
 *
 * <p>One warning is kept once however often it is added (an import checks its rows before it saves
 * them), and at most {@link #MAX} are kept: a file of thousands of prices names the first ones.
 */
public final class Warnings {

  /** The most warnings one answer carries. */
  public static final int MAX = 50;

  /** A price below the medicine's cost. */
  public static final String BELOW_COST = "below_cost";

  /**
   * A payment or transfer out of a money account (1000 cash, 1010 bank, 1020 mobile money) that
   * leaves the account below zero in the books: saved, not refused (the owner's decision of 6 Dec
   * 2026, api#145).
   */
  public static final String ACCOUNT_OVERDRAWN = "account_overdrawn";

  private static final ThreadLocal<LinkedHashSet<Warning>> CURRENT = new ThreadLocal<>();

  private Warnings() {}

  /**
   * One warning: a stable {@code reason}, a sentence a person reads, the input it is about ({@code
   * field}, a JSON path, or null) and, for a price, the medicine, the plan ({@code null} for Normal
   * Sale), the price and the cost it is below; for a money account, its code ({@code account}, such
   * as "1020") and its balance once the payment is booked ({@code balance}, below zero).
   */
  public record Warning(
      String reason,
      String message,
      String field,
      UUID productUid,
      String product,
      String plan,
      BigDecimal price,
      BigDecimal cost,
      String account,
      BigDecimal balance) {

    /** A price's warning: no account. */
    public Warning(
        String reason,
        String message,
        String field,
        UUID productUid,
        String product,
        String plan,
        BigDecimal price,
        BigDecimal cost) {
      this(reason, message, field, productUid, product, plan, price, cost, null, null);
    }

    /** A money account's warning: no medicine, plan or price. */
    public static Warning account(
        String reason, String message, String field, String account, BigDecimal balance) {
      return new Warning(reason, message, field, null, null, null, null, null, account, balance);
    }
  }

  /** Opens the request's list (the edge, as a request starts). */
  public static void enter() {
    CURRENT.set(new LinkedHashSet<>());
  }

  /** Clears the request's list (the edge, as a request ends). */
  public static void leave() {
    CURRENT.remove();
  }

  /** Adds {@code warning} to the request's list; nothing outside a request. */
  public static void add(Warning warning) {
    LinkedHashSet<Warning> current = CURRENT.get();
    if (current != null && warning != null && current.size() < MAX) {
      current.add(warning);
    }
  }

  /** The request's warnings so far, in the order added, and an empty list from now on. */
  public static List<Warning> drain() {
    LinkedHashSet<Warning> current = CURRENT.get();
    if (current == null || current.isEmpty()) {
      return List.of();
    }
    List<Warning> out = List.copyOf(current);
    current.clear();
    return out;
  }
}
