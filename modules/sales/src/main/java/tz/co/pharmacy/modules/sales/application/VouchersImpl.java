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
  private final tz.co.pharmacy.platform.persistence.audit.AuditLog audit;
  private final VoucherAttempts attempts;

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
    } else {
      requireStrong(code);
      if (vouchers.existsByCodeIgnoreCase(code)) {
        throw Refusal.conflict("duplicate_voucher", "A voucher with code " + code + " exists.");
      }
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

  @Override
  @Transactional
  public VoucherView reissue(UUID uid, String reason) {
    String why = Checks.optionalText(reason, "reason", 500);
    if (why == null) {
      throw Refusal.invalid(
          "reason_required", "Say why the voucher is reissued (a reason is required).", "reason");
    }
    Voucher lost = visibleForChange(uid);
    String lostCode = VoucherIssued.masked(lost.getCode());
    if (!"ACTIVE".equals(lost.getStatus())) {
      throw Refusal.invalid(
          "voucher_not_active",
          "Voucher " + lostCode + " is no longer active; there is nothing to reissue.",
          "uid");
    }
    if (lost.getExpiresOn() != null && lost.getExpiresOn().isBefore(calendar.today())) {
      throw Refusal.invalid(
          "voucher_expired", "Voucher " + lostCode + " has expired; it cannot be reissued.", "uid");
    }
    BigDecimal balance = Amounts.money(lost.getBalance());
    // The balance moves to a new bearer code: above the approval limit a manager approves it.
    approvals.require(
        tz.co.pharmacy.platform.approval.ApprovalActions.VOUCHER_REISSUE,
        balance,
        "Voucher " + lostCode);
    String code;
    do {
      code = generated();
    } while (vouchers.existsByCodeIgnoreCase(code));
    Voucher replacement = vouchers.save(Voucher.reissueOf(lost, code));
    lost.replacedBy(replacement);
    vouchers.flush();
    String newCode = VoucherIssued.masked(replacement.getCode());
    events.publish(
        "voucher.reissued",
        meta ->
            new tz.co.pharmacy.modules.sales.events.VoucherReissued(
                meta,
                replacement.getUid(),
                newCode,
                lost.getUid(),
                lostCode,
                replacement.getBranchUid(),
                balance,
                why));
    java.util.Map<String, Object> details = new java.util.LinkedHashMap<>();
    details.put("voucher", lostCode);
    details.put("voucherUid", String.valueOf(lost.getUid()));
    details.put("reissuedAs", newCode);
    details.put("reissuedAsUid", String.valueOf(replacement.getUid()));
    details.put("balance", balance);
    details.put("reason", why);
    audit.record(
        "VOUCHER_REISSUED",
        "Voucher",
        lost.getUid(),
        java.util.Map.of("status", "ACTIVE", "code", lostCode),
        details);
    // The one answer that carries the new code in full, as for a voucher sold.
    return view(replacement, replacement.getCode());
  }

  /** The voucher, locked; another branch's voucher is not found for a user limited to one. */
  private Voucher visibleForChange(UUID uid) {
    Voucher voucher =
        vouchers
            .lockByUid(Checks.required(uid, "uid"))
            .orElseThrow(() -> Refusal.notFound("voucher_not_found", "No such voucher."));
    UUID branch = ExecutionContext.branchUid().orElse(null);
    if (branch != null
        && voucher.getBranchUid() != null
        && !branch.equals(voucher.getBranchUid())) {
      throw Refusal.notFound("voucher_not_found", "No such voucher.");
    }
    return voucher;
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
    // QA-SALES-3: a cashier who typed too many unknown codes waits, whatever this one is.
    attempts.requireAllowed(field);
    Voucher voucher =
        vouchers
            .lockByCode(code.trim())
            .orElseThrow(
                () -> {
                  attempts.wrongCode();
                  return Refusal.invalid("voucher_not_found", "No voucher " + code + ".", field);
                });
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

  /**
   * Puts {@code amount} back on the voucher named by {@code code}: a refund of a sale it paid. A
   * voucher since lost and reissued is credited through its replacement, the one the customer now
   * holds (QA-SALES-7, api#148), following the chain if that one was reissued too. Returns the code
   * of the voucher credited, for the refund line to name it.
   */
  @Transactional
  String creditBack(String code, BigDecimal amount) {
    Voucher voucher =
        vouchers
            .lockByCode(code)
            .orElseThrow(
                () ->
                    Refusal.invalid(
                        "voucher_not_found", "No voucher " + code + ".", "refundMethod"));
    // A chain is a few links at most; the bound only guards against a loop in bad data.
    for (int hops = 0; voucher.getReplacedByVoucherUid() != null && hops < 100; hops++) {
      UUID next = voucher.getReplacedByVoucherUid();
      voucher =
          vouchers
              .lockByUid(next)
              .orElseThrow(
                  () ->
                      Refusal.invalid(
                          "voucher_not_found", "No voucher " + code + ".", "refundMethod"));
    }
    voucher.refunded(Amounts.money(amount));
    return voucher.getCode();
  }

  /**
   * A new voucher holding a return's cash share the drawer could not pay (owner's decision of 6 Dec
   * 2026, api#144): no money came in for it ({@code paidBy} REFUND), so no voucher.issued is
   * published; the return's VOUCHER share books the liability (Cr 2300). It has no expiry and is
   * held by the sale's customer, if named. The refund's approval covers it.
   */
  @Transactional
  Voucher issueForRefund(BigDecimal value, String holderName) {
    String code;
    do {
      code = generated();
    } while (vouchers.existsByCodeIgnoreCase(code));
    UUID branch = ExecutionContext.current().map(f -> f.branchUid()).orElse(null);
    return vouchers.save(
        new Voucher(
            code,
            Amounts.money(value),
            null,
            holderName == null || holderName.isBlank()
                ? null
                : holderName.substring(0, Math.min(120, holderName.length())),
            Voucher.REFUND,
            branch));
  }

  /** The shortest code a person may choose for a voucher (QA-SALES-3, api#105). */
  static final int MIN_CODE_LENGTH = 8;

  /**
   * A code chosen by hand must not be easy to guess (QA-SALES-3, owner's decision of 6 Dec 2026):
   * at least {@link #MIN_CODE_LENGTH} letters and digits, not one character repeated ({@code
   * AAAAAAAA}), not a run up or down ({@code 12345678}, {@code HGFEDCBA}). Otherwise 422 {@code
   * weak_voucher_code} on {@code code}, with {@code rule} (too_short, one_character, sequential)
   * and {@code minLength}. Dashes and spaces are kept in the code but not counted.
   */
  static void requireStrong(String code) {
    String letters = code.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    String rule = null;
    String detail = null;
    if (letters.length() < MIN_CODE_LENGTH) {
      rule = "too_short";
      detail =
          "A voucher code needs at least "
              + MIN_CODE_LENGTH
              + " letters and digits; leave it"
              + " empty to have one made.";
    } else if (letters.chars().distinct().count() == 1) {
      rule = "one_character";
      detail = "A voucher code cannot be one character repeated; leave it empty to have one made.";
    } else if (run(letters, 1) || run(letters, -1)) {
      rule = "sequential";
      detail =
          "A voucher code cannot be a run of letters or digits (such as 12345678); leave it empty"
              + " to have one made.";
    }
    if (rule != null) {
      throw Refusal.invalid("weak_voucher_code", detail, "code")
          .with("rule", rule)
          .with("minLength", MIN_CODE_LENGTH);
    }
  }

  /** Whether each character is the one before it plus {@code step}. */
  private static boolean run(String letters, int step) {
    for (int i = 1; i < letters.length(); i++) {
      if (letters.charAt(i) - letters.charAt(i - 1) != step) {
        return false;
      }
    }
    return true;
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
        v.getCreatedBy(),
        v.getReplacesVoucherUid(),
        v.getReplacedByVoucherUid());
  }
}
