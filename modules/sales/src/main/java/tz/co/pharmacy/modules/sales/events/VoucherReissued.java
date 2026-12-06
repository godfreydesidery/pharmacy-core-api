package tz.co.pharmacy.modules.sales.events;

import java.math.BigDecimal;
import java.util.UUID;
import tz.co.pharmacy.platform.kernel.DomainEvent;
import tz.co.pharmacy.platform.kernel.EventMetadata;

/**
 * {@code voucher.reissued}: a lost voucher ({@code replacesVoucherUid}, code {@code replacedCode})
 * was voided and {@code balance} moved onto a new voucher ({@code voucherUid}, code {@code code}),
 * owner's decision of 6 Dec 2026. The books move the balance from one voucher to the other inside
 * 2300 Vouchers outstanding, which stays as it was. Both codes are masked as in {@link
 * VoucherIssued}.
 */
public record VoucherReissued(
    EventMetadata metadata,
    UUID voucherUid,
    String code,
    UUID replacesVoucherUid,
    String replacedCode,
    UUID branchUid,
    BigDecimal balance,
    String reason)
    implements DomainEvent {}
