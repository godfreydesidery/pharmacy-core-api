package tz.co.pharmacy.delivery.api.v1.imports;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
import tz.co.pharmacy.platform.kernel.Refusal;

/**
 * A manager's approval an import needs (QA-IMP-1): the members of the {@code 403 approval_required}
 * problem a single request gets ({@code action}, {@code amount}, {@code reference}, {@code
 * selfApproval}), and the branch the approval is bound to ({@code branchUid}: the import's own
 * {@code X-Branch-Id}, or null when it named none).
 *
 * <p>A client asks for exactly this, {@code POST /approvals} with the {@code action}, {@code
 * amount} and {@code reference} and the same branch, and sends the import again with the token as
 * {@code X-Approval}. The approval covers only that action, reference, branch, person and an amount
 * up to the one approved ({@code platform.approval.Approvals}); any other is refused.
 *
 * <p>QA-IMP-2: an import's approval covers exactly what the file does: its amount is the whole
 * file's (the total value of late opening stock, the deepest percent of deep prices; 0 for class
 * changes, as one product's), and its reference names the first thing it covers, how many more, and
 * ends with a digest of all of them. {@code items} lists what it covers in words a manager reads,
 * such as {@code Morphine 10mg (P00003): CONTROLLED → OTC} (at most 50; {@code itemCount} counts
 * them all); both absent for an approval that covers one thing named by its reference.
 */
public record ImportApproval(
    String action,
    BigDecimal amount,
    String reference,
    UUID branchUid,
    boolean selfApproval,
    @JsonInclude(JsonInclude.Include.NON_NULL) List<String> items,
    @JsonInclude(JsonInclude.Include.NON_NULL) Integer itemCount) {

  /** The reasons whose problem names an approval: needed, or sent and not matching. */
  static final Set<String> REASONS = Set.of("approval_required", "approval_invalid");

  /** The approval {@code refusal} asks for, or null when it asks for none. */
  static ImportApproval of(Refusal refusal) {
    Map<String, Object> extras = refusal.extras();
    if (!REASONS.contains(refusal.reason()) || !(extras.get("action") instanceof String action)) {
      return null;
    }
    BigDecimal amount =
        extras.get("amount") instanceof Number number
            ? new BigDecimal(number.toString())
            : BigDecimal.ZERO;
    List<String> items =
        extras.get("items") instanceof List<?> list
            ? list.stream().map(String::valueOf).toList()
            : null;
    return new ImportApproval(
        action,
        amount,
        extras.get("reference") instanceof String reference ? reference : null,
        ExecutionContext.branchUid().orElse(null),
        Boolean.TRUE.equals(extras.get("selfApproval")),
        items,
        items == null
            ? null
            : extras.get("itemCount") instanceof Number count ? count.intValue() : items.size());
  }

  /** Whether {@code other} asks for the same approval (action, amount and reference). */
  boolean same(ImportApproval other) {
    return action.equals(other.action())
        && amount.compareTo(other.amount()) == 0
        && java.util.Objects.equals(reference, other.reference());
  }
}
