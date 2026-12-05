package tz.co.pharmacy.modules.sales.application;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tz.co.pharmacy.modules.sales.domain.Voucher;
import tz.co.pharmacy.modules.sales.events.VoucherIssued;
import tz.co.pharmacy.modules.sales.persistence.VoucherRepository;
import tz.co.pharmacy.modules.sales.ports.inbound.PaymentMethod;
import tz.co.pharmacy.modules.sales.ports.inbound.Vouchers;
import tz.co.pharmacy.modules.sales.ports.outbound.SalesCurrencies;
import tz.co.pharmacy.platform.bus.DomainEventPublisher;
import tz.co.pharmacy.platform.kernel.Amounts;
import tz.co.pharmacy.platform.kernel.Checks;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.kernel.TenantCalendar;
import tz.co.pharmacy.platform.persistence.Keyset;
import tz.co.pharmacy.platform.persistence.Specs;

@Service
@RequiredArgsConstructor
class VouchersImpl implements Vouchers {

  private static final Set<PaymentMethod> PAID_BY =
      EnumSet.of(
          PaymentMethod.CASH,
          PaymentMethod.MOBILE_MONEY,
          PaymentMethod.CARD,
          PaymentMethod.BANK_TRANSFER);
  private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

  private final VoucherRepository vouchers;
  private final DomainEventPublisher events;
  private final TenantCalendar calendar;
  private final SalesCurrencies currencies;
  private final tz.co.pharmacy.platform.approval.Approvals approvals;
  private final ShiftsImpl shifts;

  @Override
  @Transactional
  public VoucherView issue(IssueVoucherCommand c) {
    // A voucher sold is money in a drawer: with the pharmacy's rule, the seller's open shift.
    shifts.requireOpenShift();
    BigDecimal value = Checks.required(c.value(), "value");
    if (value.signum() <= 0) {
      throw Refusal.invalid("invalid_amount", "value must be more than zero.", "value");
    }
    PaymentMethod paidBy = c.paidBy() == null ? PaymentMethod.CASH : c.paidBy();
    if (!PAID_BY.contains(paidBy)) {
      throw Refusal.invalid(
          "invalid_payment_method",
          "A voucher is paid in cash, card, mobile money or bank.",
          "paidBy");
    }
    // A voucher is money: above the pharmacy's approval limit a manager approves it.
    approvals.require(
        tz.co.pharmacy.platform.approval.ApprovalActions.VOUCHER, value, c.holderName());
    if (c.expiresOn() != null && c.expiresOn().isBefore(calendar.today())) {
      throw Refusal.invalid("invalid_expiry", "expiresOn has passed.", "expiresOn");
    }
    String code = Checks.optionalText(c.code(), "code", 24);
    if (code == null) {
      do {
        code = generated();
      } while (vouchers.existsByCodeIgnoreCase(code));
    } else if (vouchers.existsByCodeIgnoreCase(code)) {
      throw Refusal.conflict("duplicate_voucher", "A voucher with code " + code + " exists.");
    }
    UUID branch = ExecutionContext.current().map(f -> f.branchUid()).orElse(null);
    Voucher voucher =
        vouchers.save(
            new Voucher(
                code.toUpperCase(),
                value,
                c.expiresOn(),
                Checks.optionalText(c.holderName(), "holderName", 120),
                paidBy.name(),
                branch));
    events.publish(
        "voucher.issued",
        meta ->
            new VoucherIssued(
                meta,
                voucher.getUid(),
                // The code spends the voucher: the event (kept in platform.event_publication, and
                // the
                // journal's reference) names it by its last characters only.
                VoucherIssued.masked(voucher.getCode()),
                branch,
                voucher.getInitialValue(),
                voucher.getPaidBy()));
    // The one answer that carries the code in full: the seller hands it to the holder (QA-SALES-5).
    return view(voucher, voucher.getCode());
  }

  @Override
  @Transactional(readOnly = true)
  public Page<VoucherView> list(PageQuery query) {
    return Keyset.page(vouchers, Specs.all(), query, VouchersImpl::view);
  }

  @Override
  @Transactional
  public VoucherView voidVoucher(UUID uid, String reason) {
    String why = Checks.optionalText(reason, "reason", 500);
    if (why == null) {
      throw Refusal.invalid(
          "reason_required", "Say why the voucher is voided (a reason is required).", "reason");
    }
    Voucher voucher =
        vouchers
            .lockByUid(Checks.required(uid, "uid"))
            .orElseThrow(() -> Refusal.notFound("voucher_not_found", "No such voucher."));
    UUID branch = ExecutionContext.branchUid().orElse(null);
    if (branch != null
        && voucher.getBranchUid() != null
        && !branch.equals(voucher.getBranchUid())) {
      // A user limited to one branch voids only that branch's vouchers.
      throw Refusal.notFound("voucher_not_found", "No such voucher.");
    }
    if (!"ACTIVE".equals(voucher.getStatus())) {
      throw Refusal.invalid(
          "voucher_not_active",
          "Voucher " + VoucherIssued.masked(voucher.getCode()) + " is no longer active.",
          "uid");
    }
    BigDecimal balance = Amounts.money(voucher.getBalance());
    if (balance.signum() > 0) {
      // Money the holder paid for: a manager decides, every time (QA-FIN-2).
      approvals.require(
          tz.co.pharmacy.platform.approval.ApprovalActions.VOUCHER_VOID,
          balance,
          "Voucher " + VoucherIssued.masked(voucher.getCode()));
    }
    voucher.voided();
    if (balance.signum() > 0) {
      events.publish(
          "voucher.voided",
          meta ->
              new tz.co.pharmacy.modules.sales.events.VoucherVoided(
                  meta,
                  voucher.getUid(),
                  VoucherIssued.masked(voucher.getCode()),
                  voucher.getBranchUid(),
                  balance,
                  why));
    }
    return view(voucher);
  }

  /**
   * Spends {@code amount} of the voucher named by {@code code} at the till; 422 voucher_not_found,
   * voucher_not_active, voucher_expired or voucher_short.
   */
  @Transactional
  void spend(String code, BigDecimal amount, String field) {
    if (code == null || code.isBlank()) {
      throw Refusal.invalid("voucher_code_required", "Enter the voucher code.", field);
    }
    Voucher voucher =
        vouchers
            .lockByCode(code.trim())
            .orElseThrow(
                () -> Refusal.invalid("voucher_not_found", "No voucher " + code + ".", field));
    if (!"ACTIVE".equals(voucher.getStatus())) {
      throw Refusal.invalid(
          "voucher_not_active",
          "Voucher "
              + voucher.getCode()
              + ("VOID".equals(voucher.getStatus()) ? " has been voided." : " has been used up.")
              + " It can no longer be spent.",
          field);
    }
    if (voucher.getExpiresOn() != null && voucher.getExpiresOn().isBefore(calendar.today())) {
      throw Refusal.invalid(
          "voucher_expired",
          "Voucher "
              + voucher.getCode()
              + " expired on "
              + voucher
                  .getExpiresOn()
                  .format(
                      java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH))
              + ".",
          field);
    }
    if (voucher.getBalance().compareTo(Amounts.money(amount)) < 0) {
      throw Refusal.invalid(
          "voucher_short",
          "Voucher "
              + voucher.getCode()
              + " has only "
              + Amounts.display(currencies.baseCurrency(), voucher.getBalance())
              + " left.",
          field);
    }
    voucher.spend(Amounts.money(amount));
  }

  /** Puts {@code amount} back on the voucher named by {@code code}: a refund of a sale it paid. */
  @Transactional
  void creditBack(String code, BigDecimal amount) {
    Voucher voucher =
        vouchers
            .lockByCode(code)
            .orElseThrow(
                () ->
                    Refusal.invalid(
                        "voucher_not_found", "No voucher " + code + ".", "refundMethod"));
    voucher.refunded(Amounts.money(amount));
  }

  private String generated() {
    StringBuilder sb = new StringBuilder("V-");
    java.security.SecureRandom random = new java.security.SecureRandom();
    for (int i = 0; i < 8; i++) {
      if (i == 4) {
        sb.append('-');
      }
      sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
    }
    return sb.toString();
  }

  /**
   * A voucher as lists and the void answer show it: the code masked to its last four characters, as
   * in the voucher.issued event and the export. The code spends the voucher, and everyone who sells
   * sees these lists, so a full code here let a cashier spend a customer's voucher (QA-SALES-5).
   */
  private static VoucherView view(Voucher v) {
    return view(v, VoucherIssued.masked(v.getCode()));
  }

  private static VoucherView view(Voucher v, String code) {
    return new VoucherView(
        v.getUid(),
        code,
        v.getInitialValue(),
        v.getBalance(),
        v.getExpiresOn(),
        v.getHolderName(),
        v.getPaidBy(),
        v.getStatus(),
        v.getCreatedAt(),
        v.getCreatedBy());
  }
}
