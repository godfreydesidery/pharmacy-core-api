package tz.co.pharmacy.delivery.api.v1.imports;

import java.util.ArrayList;
import java.util.List;

/**
 * The answer to a check or an import. {@code rows} counts the rows read, {@code creating} and
 * {@code updating} what they would add and change. {@code saved} is true only when an import wrote
 * every row; with any problem nothing is written. {@code problems} lists at most {@link #SHOWN},
 * {@code problemCount} counts them all.
 *
 * <p>{@code approvals} (QA-IMP-1, QA-IMP-2): the managers' approvals the import needs, each once,
 * in the order met; empty when it needs none. An import's changes are approved for the whole file
 * (class changes, late opening stock, deep prices), each approval covering exactly what the file
 * does: its amount the whole file's, its reference naming what it covers with a digest of all of
 * it, its {@code items} listing them. Class changes to or from CONTROLLED have an approval of their
 * own, apart from the other class changes, so a file may need two SCHEDULE_CHANGE approvals. When
 * every problem is an approval, the file imports once each is approved: sent again with {@code
 * X-Approval} carrying one token per approval, comma-separated (the list header a single request
 * uses for two approvals). The same file only: a file changed after its check needs its own
 * approvals, and an approval that does not cover it is refused ({@code approval_invalid}). An
 * approval the check could not foresee comes back on that import as a new {@code
 * approval_required}: asked for and sent again with the others, as a request needing two approvals
 * does.
 */
public record ImportReport(
    String kind,
    int rows,
    int creating,
    int updating,
    boolean saved,
    int problemCount,
    List<ImportProblem> problems,
    List<ImportApproval> approvals) {

  static final int SHOWN = 500;

  static ImportReport of(
      String kind, int rows, int creating, int updating, boolean saved, List<ImportProblem> all) {
    return new ImportReport(
        kind,
        rows,
        creating,
        updating,
        saved,
        all.size(),
        all.size() > SHOWN ? List.copyOf(all.subList(0, SHOWN)) : List.copyOf(all),
        approvals(all));
  }

  /** Every approval the problems name, each once (action, amount and reference), in order. */
  private static List<ImportApproval> approvals(List<ImportProblem> all) {
    List<ImportApproval> needed = new ArrayList<>();
    for (ImportProblem problem : all) {
      ImportApproval approval = problem.approval();
      if (approval != null && needed.stream().noneMatch(approval::same)) {
        needed.add(approval);
      }
    }
    return List.copyOf(needed);
  }
}
