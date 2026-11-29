package tz.co.pharmacy.modules.sales.events;

import java.math.BigDecimal;
import java.util.UUID;
import tz.co.pharmacy.platform.kernel.DomainEvent;
import tz.co.pharmacy.platform.kernel.EventMetadata;

/**
 * {@code voucher.voided}: a voucher was cancelled with {@code balance} still on it, which the books
 * take out of 2300 Vouchers outstanding (QA-FIN-2). {@code code} is masked as in {@link
 * VoucherIssued}.
 */
public record VoucherVoided(
    EventMetadata metadata,
    UUID voucherUid,
    String code,
    UUID branchUid,
    BigDecimal balance,
    String reason)
    implements DomainEvent {}
