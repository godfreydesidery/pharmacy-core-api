package tz.co.pharmacy.platform.kernel;

/**
 * The owner's decision of 6 Dec 2026 (#123, #131): what applies at every branch, such as a
 * tenant-wide promotion, a price list, a Normal Sale price or a pricing setting, is created,
 * changed or switched on only by someone who works at every branch (or the owner). A manager
 * limited to some branches sets prices for their own branches.
 */
public final class AllBranches {

  /** The refusal's reason: 403 all_branches_required. */
  public static final String REASON = "all_branches_required";

  private AllBranches() {}

  /**
   * Refuses (403 all_branches_required, about {@code field} when not null) unless the actor works
   * at every branch ({@link ExecutionContext#allBranches()}); {@code what} names what applies at
   * every branch, such as "a promotion for every branch".
   */
  public static void require(String what, String field) {
    if (!ExecutionContext.allBranches()) {
      Refusal refusal =
          Refusal.forbidden(
              REASON,
              "Only someone who works at every branch may change "
                  + what
                  + ": it applies at every branch.");
      throw field == null ? refusal : refusal.about(field);
    }
  }
}
