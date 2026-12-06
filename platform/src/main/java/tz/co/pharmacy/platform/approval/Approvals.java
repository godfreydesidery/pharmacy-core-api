package tz.co.pharmacy.platform.approval;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tz.co.pharmacy.platform.kernel.Amounts;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.persistence.TenantContext;
import tz.co.pharmacy.platform.persistence.audit.AuditLog;

/**
 * A second person's approval for a sensitive action (segregation of duties; the PRD's POS-13,
 * INV-5, INV-7, ACC-1). The owner's rules of 23 Nov 2026: refunds, stock write-offs, vouchers, deep
 * discounts and promotions need a manager above the pharmacy's approval limit; some actions always
 * do.
 *
 * <p>How it runs, the same for every action:
 *
 * <ol>
 *   <li>A service calls {@link #require(String, BigDecimal, String)} inside its transaction. Below
 *       the limit nothing happens. Above it, without an approval, it refuses with {@code 403
 *       approval_required} and the problem's {@code action} and {@code amount}.
 *   <li>On the same screen a manager types their sign-in and password; {@code POST /approvals}
 *       checks them (another person, holding {@code approvals.grant} in this pharmacy and branch)
 *       and {@link #grant} keeps a single-use approval, valid {@link #LIFETIME}, for that action,
 *       amount and requester.
 *   <li>The request is sent again with {@code X-Approval: pap_…}; {@code require} consumes it in
 *       the same transaction (a rolled-back action leaves it unused) and audits who approved.
 * </ol>
 *
 * <p>Approvals live in {@code platform.approvals} (forced row-level security): any instance can
 * check one, and one cannot be used twice. A root administrator, acting with every permission,
 * needs none.
 */
@Component
public class Approvals {

  public static final Duration LIFETIME = Duration.ofMinutes(2);
  public static final String HEADER = "X-Approval";

  private static final SecureRandom RANDOM = new SecureRandom();

  private final JdbcTemplate jdbc;
  private final ObjectProvider<ApprovalPolicy> policy;
  private final ObjectProvider<SelfApproval> selfApproval;
  private final AuditLog audit;
  private final Clock clock;

  Approvals(
      DataSource dataSource,
      ObjectProvider<ApprovalPolicy> policy,
      ObjectProvider<SelfApproval> selfApproval,
      AuditLog audit,
      Clock clock) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.policy = policy;
    this.selfApproval = selfApproval;
    this.audit = audit;
    this.clock = clock;
  }

  /** Whether {@code action} of {@code amount} needs an approval in this pharmacy. */
  public boolean needed(String action, BigDecimal amount) {
    if (ExecutionContext.rootAdmin()) {
      return false;
    }
    ApprovalPolicy rules = policy.getIfAvailable();
    BigDecimal limit = rules == null ? null : rules.limitFor(action);
    if (limit == null) {
      return false;
    }
    if (limit.signum() == 0) {
      return true;
    }
    return amount != null && Amounts.money(amount).compareTo(limit) > 0;
  }

  /**
   * Lets {@code action} of {@code amount} go ahead: at once when it needs no approval, otherwise
   * consuming the approval the request carries, or refusing with {@code 403 approval_required}.
   * {@code reference} (a sale number, a product…) goes into the audit trail. Returns the manager
   * who approved, or empty when none was needed (a destruction names them as its witness).
   */
  public Optional<Approver> require(String action, BigDecimal amount, String reference) {
    return require(action, amount, reference, null);
  }

  /**
   * {@link #require(String, BigDecimal, String)} for an approval that covers several things (the
   * rows of an import, QA-IMP-2): a refusal also lists them, as {@code items} (at most {@link
   * ApprovalReference#ITEMS_SHOWN}, in words a person reads: the medicine and its change) and
   * {@code itemCount}, so the manager sees what they approve. {@code items} null lists nothing.
   */
  public Optional<Approver> require(
      String action, BigDecimal amount, String reference, List<String> items) {
    return require(action, amount, reference, items, false);
  }

  /**
   * {@link #require(String, BigDecimal, String, List)} for a change that applies at every branch (a
   * Normal Sale price, a plan or price list, a promotion for every branch): the approval is used
   * only when the manager who gave it works at every branch, whatever branch the request named
   * (QA-APPR-3, api#149; the owner's decision of 6 Dec 2026, #131). Otherwise 403 {@code
   * all_branches_required}, and the approval stays unused.
   */
  public Optional<Approver> requireAtEveryBranch(
      String action, BigDecimal amount, String reference, List<String> items) {
    return require(action, amount, reference, items, true);
  }

  private Optional<Approver> require(
      String action, BigDecimal amount, String reference, List<String> items, boolean everyBranch) {
    if (!needed(action, amount)) {
      return Optional.empty();
    }
    BigDecimal value = amount == null ? Amounts.ZERO : Amounts.money(amount);
    List<String> tokens = ApprovalContext.tokens();
    if (tokens.isEmpty() || ApprovalContext.isCollecting()) {
      Refusal needed =
          Refusal.forbidden(
                  "approval_required",
                  "A manager must approve this ("
                      + action.toLowerCase().replace('_', ' ')
                      + (value.signum() > 0 ? ", " + value.toPlainString() : "")
                      + ").")
              .with("action", action)
              .with("amount", value)
              .with("reference", reference)
              .with("selfApproval", selfApprovalAllowed(action));
      needed = listing(needed, items);
      if (ApprovalContext.collected(needed)) {
        // A dry run (an import's check): noted, and the run goes on to find the others.
        return Optional.empty();
      }
      throw needed;
    }
    UUID requester = ExecutionContext.actor().uid();
    UUID branch = ExecutionContext.branchUid().orElse(null);
    List<Map<String, Object>> used = List.of();
    // A request may carry several approvals (one per action it needs); use the one for this.
    for (String token : tokens) {
      if (everyBranch) {
        requireEveryBranchApprover(token, action, value, requester, reference, branch);
      }
      used =
          jdbc.queryForList(
              // QA-APPR-1: the approval is used only for what it was given for: the same action,
              // reference (sale, document or holder) and branch, by the same person, up to the
              // amount approved, once, before it expires.
              "update platform.approvals set used_at = ?, used_reference = ?"
                  + " where token_hash = ? and action = ? and amount >= ? and requested_by_uid = ?"
                  + " and reference is not distinct from ? and branch_uid is not distinct from ?"
                  + " and used_at is null and expires_at > ?"
                  + " returning approved_by_uid, approved_by_name, self_approved",
              Timestamp.from(clock.instant()),
              reference,
              hash(token),
              action,
              value,
              requester,
              reference,
              branch,
              Timestamp.from(clock.instant()));
      if (!used.isEmpty()) {
        break;
      }
    }
    if (used.isEmpty()) {
      boolean forThisAction =
          jdbc.queryForObject(
                  "select count(*) from platform.approvals where token_hash in ("
                      + String.join(",", java.util.Collections.nCopies(tokens.size(), "?"))
                      + ") and action = ?",
                  Integer.class,
                  java.util.stream.Stream.concat(
                          tokens.stream().map(Approvals::hash), java.util.stream.Stream.of(action))
                      .toArray())
              > 0;
      if (!forThisAction) {
        // The approvals sent are for other actions of this request: this one needs its own.
        Refusal also =
            Refusal.forbidden(
                    "approval_required",
                    "A manager must also approve this ("
                        + action.toLowerCase().replace('_', ' ')
                        + (value.signum() > 0 ? ", " + value.toPlainString() : "")
                        + ").")
                .with("action", action)
                .with("amount", value)
                .with("reference", reference)
                .with("selfApproval", selfApprovalAllowed(action));
        throw listing(also, items);
      }
      Refusal invalid =
          Refusal.forbidden(
                  "approval_invalid",
                  "That approval was given for another request, branch or amount, has expired or"
                      + " was used; ask again.")
              .with("action", action)
              .with("amount", value)
              .with("reference", reference)
              .with("selfApproval", selfApprovalAllowed(action));
      throw listing(invalid, items);
    }
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("action", action);
    details.put("amount", value);
    details.put("reference", reference);
    details.put("approvedBy", used.getFirst().get("approved_by_name"));
    details.put("approvedByUid", String.valueOf(used.getFirst().get("approved_by_uid")));
    boolean self = Boolean.TRUE.equals(used.getFirst().get("self_approved"));
    details.put("selfApproved", self);
    audit.record("APPROVAL_USED", "Approval", requester, null, details);
    Object approverUid = used.getFirst().get("approved_by_uid");
    return Optional.of(
        new Approver(
            approverUid instanceof UUID uid ? uid : UUID.fromString(String.valueOf(approverUid)),
            String.valueOf(used.getFirst().get("approved_by_name")),
            self));
  }

  /**
   * QA-APPR-3 (api#149): refuses (403 all_branches_required) when {@code token} would be used here
   * but was given by a manager who does not work at every branch. Checked before the approval is
   * used, so a refused one is not spent. A token that would not match is left to the use.
   */
  private void requireEveryBranchApprover(
      String token,
      String action,
      BigDecimal value,
      UUID requester,
      String reference,
      UUID branch) {
    List<Map<String, Object>> found =
        jdbc.queryForList(
            "select approved_by_uid, approved_by_name from platform.approvals"
                + " where token_hash = ? and action = ? and amount >= ? and requested_by_uid = ?"
                + " and reference is not distinct from ? and branch_uid is not distinct from ?"
                + " and used_at is null and expires_at > ?",
            hash(token),
            action,
            value,
            requester,
            reference,
            branch,
            Timestamp.from(clock.instant()));
    if (found.isEmpty()) {
      return;
    }
    Object uid = found.getFirst().get("approved_by_uid");
    UUID approver = uid instanceof UUID u ? u : UUID.fromString(String.valueOf(uid));
    SelfApproval rule = selfApproval.getIfAvailable();
    if (rule == null || !rule.worksAtEveryBranch(approver)) {
      throw Refusal.forbidden(
              tz.co.pharmacy.platform.kernel.AllBranches.REASON,
              found.getFirst().get("approved_by_name")
                  + " may not approve this: it applies at every branch, and they work only at"
                  + " some. Ask someone who works at every branch.")
          .with("action", action)
          .with("amount", value)
          .with("reference", reference);
    }
  }

  /**
   * {@code refusal} (an approval needed or not matching) listing the items it covers, when it
   * covers several: {@code items} (at most {@link ApprovalReference#ITEMS_SHOWN}) and {@code
   * itemCount}.
   */
  private static Refusal listing(Refusal refusal, List<String> items) {
    if (items == null) {
      return refusal;
    }
    Refusal listed = refusal.with("items", ApprovalReference.shown(items));
    return listed.with("itemCount", items.size());
  }

  /**
   * Whether the person asking may approve {@code action} themselves (the problem's selfApproval
   * member).
   */
  private boolean selfApprovalAllowed(String action) {
    SelfApproval rule = selfApproval.getIfAvailable();
    return rule != null && rule.allowed(action);
  }

  /**
   * The manager whose approval a request used; {@code selfApproved} when the pharmacy's owner,
   * alone able to approve there, approved their own request.
   */
  public record Approver(UUID uid, String name, boolean selfApproved) {

    public Approver(UUID uid, String name) {
      this(uid, name, false);
    }
  }

  /** What {@link #grant} hands back: the token to send as {@link #HEADER}, once. */
  public record Granted(
      String token, String action, BigDecimal amount, Instant expiresAt, boolean selfApproved) {}

  /**
   * Keeps an approval by {@code approverUid} of {@code action} up to {@code amount} for {@code
   * requesterUid}; the caller has checked the approver's password and permission.
   */
  public Granted grant(
      String action,
      BigDecimal amount,
      UUID requesterUid,
      UUID approverUid,
      String approverName,
      String reference) {
    return grant(action, amount, requesterUid, approverUid, approverName, reference, false);
  }

  /**
   * {@link #grant}, recording whether the requester approved their own request ({@code
   * selfApproved}: the owner alone, after typing their password; platform V11). A self-approval is
   * audited as APPROVAL_SELF_GRANTED.
   */
  public Granted grant(
      String action,
      BigDecimal amount,
      UUID requesterUid,
      UUID approverUid,
      String approverName,
      String reference,
      boolean selfApproved) {
    UUID tenant = TenantContext.requireTenant();
    BigDecimal value = amount == null ? Amounts.ZERO : Amounts.money(amount);
    byte[] random = new byte[32];
    RANDOM.nextBytes(random);
    String token = "pap_" + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    Instant now = clock.instant();
    Instant expires = now.plus(LIFETIME);
    jdbc.update(
        "insert into platform.approvals (uid, tenant_uid, token_hash, action, amount, reference,"
            + " requested_by_uid, approved_by_uid, approved_by_name, branch_uid, created_at,"
            + " expires_at, self_approved) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        UUID.randomUUID(),
        tenant,
        hash(token),
        action,
        value,
        reference,
        requesterUid,
        approverUid,
        approverName,
        ExecutionContext.branchUid().orElse(null),
        Timestamp.from(now),
        Timestamp.from(expires),
        selfApproved);
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("action", action);
    details.put("amount", value);
    details.put("reference", reference);
    details.put("requestedByUid", String.valueOf(requesterUid));
    details.put("approvedBy", approverName);
    details.put("selfApproved", selfApproved);
    audit.record(
        selfApproved ? "APPROVAL_SELF_GRANTED" : "APPROVAL_GRANTED",
        "Approval",
        approverUid,
        null,
        details);
    return new Granted(token, action, value, expires, selfApproved);
  }

  static String hash(String token) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
