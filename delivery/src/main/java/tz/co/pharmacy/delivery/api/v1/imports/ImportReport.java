package tz.co.pharmacy.delivery.api.v1.imports;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The answer to a check or an import. {@code rows} counts the rows read, {@code creating} and
 * {@code updating} what they would add and change. {@code saved} is true only when an import wrote
 * every row; with any problem nothing is written. {@code problems} lists at most {@link #SHOWN},
 * {@code problemCount} counts them all.
 *
 * <p>{@code approvals} (QA-IMP-1): the managers' approvals the import needs, one per action, in the
 * order the rows meet them; empty when it needs none. An import is approved once per action for the
 * whole file (the first row that needs it names the reference and amount; the other rows of that
 * action are covered), so this lists exactly what the import will ask for, not every row's problem.
 * When every problem is an approval, the file imports once each is approved: sent again with {@code
 * X-Approval} carrying one token per approval, comma-separated (the list header a single request
 * uses for two approvals). An approval the check could not foresee (a later action that depends on
 * an earlier row's change) comes back on that import as a new {@code approval_required}: asked for
 * and sent again with the others, as a request needing two approvals does.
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

  /** The first approval of each action, in order. */
  private static List<ImportApproval> approvals(List<ImportProblem> all) {
    List<ImportApproval> needed = new ArrayList<>();
    Set<String> actions = new HashSet<>();
    for (ImportProblem problem : all) {
      if (problem.approval() != null && actions.add(problem.approval().action())) {
        needed.add(problem.approval());
      }
    }
    return List.copyOf(needed);
  }
}
