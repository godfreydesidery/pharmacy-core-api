package tz.co.pharmacy.modules.sales.application;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import tz.co.pharmacy.modules.sales.events.VoucherIssued;
import tz.co.pharmacy.platform.persistence.audit.AuditEntryView;
import tz.co.pharmacy.platform.persistence.audit.AuditMasks;

/**
 * Masks voucher codes in the audit trail as people read it ({@code GET /audit} and the owners'
 * digest): a voucher's entries carry its code and are labelled by it, and a refund put back onto a
 * voucher has the code as its reference. The code spends the voucher (QA-SALES-5), so it shows as
 * {@code ••••} and its last four characters, as in the voucher.issued event and the export. The
 * stored entries keep it.
 */
@Component
class VoucherAuditMasks implements AuditMasks {

  private static final String VOUCHER = "Voucher";
  private static final String REFUND = "SaleReturnRefund";

  /** The lost voucher a refund share was owed to, when it went onto its replacement (api#148). */
  private static final String ORIGINAL = "originalReference";

  @Override
  public Set<String> entityTypes() {
    return Set.of(VOUCHER, REFUND);
  }

  @Override
  public AuditEntryView masked(AuditEntryView e) {
    String member;
    if (VOUCHER.equals(e.entityType())) {
      member = "code";
    } else if (REFUND.equals(e.entityType()) && byVoucher(e)) {
      member = "reference";
    } else {
      return e;
    }
    return new AuditEntryView(
        e.uid(),
        e.at(),
        e.actor(),
        e.action(),
        e.entityType(),
        e.entityUid(),
        e.tenantUid(),
        e.branchUid(),
        masked(masked(e.before(), member), ORIGINAL),
        masked(masked(e.after(), member), ORIGINAL),
        e.correlationId(),
        e.label() == null ? null : VoucherIssued.masked(e.label()),
        e.ip(),
        e.userAgent(),
        e.sessionUid(),
        e.outcome());
  }

  private static boolean byVoucher(AuditEntryView e) {
    Object method = e.after() != null ? e.after().get("method") : null;
    if (method == null && e.before() != null) {
      method = e.before().get("method");
    }
    return "VOUCHER".equals(method);
  }

  private static Map<String, Object> masked(Map<String, Object> values, String member) {
    if (values == null || !(values.get(member) instanceof String code)) {
      return values;
    }
    Map<String, Object> out = new LinkedHashMap<>(values);
    out.put(member, VoucherIssued.masked(code));
    return out;
  }
}
