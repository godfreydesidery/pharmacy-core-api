package tz.co.pharmacy.delivery.api.v1.imports;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * What is wrong in an upload: the row (as numbered in Excel, the headings being row 1; null for the
 * file as a whole), the column's heading (null for the whole row), a stable reason code and a
 * sentence for the person.
 *
 * <p>{@code approval}: only on an {@code approval_required} (or {@code approval_invalid}) problem,
 * the manager's approval the row or the file needs, in the members a single request's 403 carries
 * (QA-IMP-1); absent on every other problem. The report's {@code approvals} lists what to ask for.
 */
public record ImportProblem(
    Integer row,
    String column,
    String reason,
    String message,
    @JsonInclude(JsonInclude.Include.NON_NULL) ImportApproval approval) {

  public ImportProblem(Integer row, String column, String reason, String message) {
    this(row, column, reason, message, null);
  }
}
