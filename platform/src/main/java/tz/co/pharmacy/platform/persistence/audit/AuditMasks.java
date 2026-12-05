package tz.co.pharmacy.platform.persistence.audit;

import java.util.Set;

/**
 * Masks what people may not read in the audit entries of some entity types, such as a voucher's
 * code, which spends the voucher (QA-SALES-5). The module that owns the records provides it.
 * Entries are masked as they are read, so the stored trail stays complete and append-only, and
 * older entries are masked too.
 */
public interface AuditMasks {

  /** The entity types this masks, as written in audit entries (e.g. "Voucher"). */
  Set<String> entityTypes();

  /** {@code entry} as people may see it: its label, before and after. */
  AuditEntryView masked(AuditEntryView entry);
}
