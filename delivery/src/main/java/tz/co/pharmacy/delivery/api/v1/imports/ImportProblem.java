package tz.co.pharmacy.delivery.api.v1.imports;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;

/**
 * What is wrong in an upload: the row (as numbered in Excel, the headings being row 1; null for the
 * file as a whole), the column's heading (null for the whole row), a stable reason code and a
 * sentence for the person.
 *
 * <p>A problem {@code approval_required} also names what to approve, as the 403 problem of a single
 * save does: the {@code action}, {@code amount} and {@code reference} to send to {@code POST
 * /approvals} before the file is imported again with {@code X-Approval} (QA-PRICE-3: a product
 * import's reference names a medicine the import cannot otherwise tell). Absent on other problems.
 */
public record ImportProblem(
    Integer row,
    String column,
    String reason,
    String message,
    @JsonInclude(JsonInclude.Include.NON_NULL) String action,
    @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal amount,
    @JsonInclude(JsonInclude.Include.NON_NULL) String reference) {

  public ImportProblem(Integer row, String column, String reason, String message) {
    this(row, column, reason, message, null, null, null);
  }
}
