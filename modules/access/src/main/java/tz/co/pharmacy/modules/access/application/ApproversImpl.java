package tz.co.pharmacy.modules.access.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tz.co.pharmacy.modules.access.domain.Membership;
import tz.co.pharmacy.modules.access.domain.User;
import tz.co.pharmacy.modules.access.persistence.MembershipRepository;
import tz.co.pharmacy.modules.access.persistence.UserRepository;
import tz.co.pharmacy.modules.access.ports.inbound.Approvers;
import tz.co.pharmacy.modules.access.ports.inbound.ClientInfo;
import tz.co.pharmacy.modules.access.ports.inbound.Permissions;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.persistence.TenantContext;
import tz.co.pharmacy.platform.persistence.limits.SharedWindows;

/**
 * The manager approving on someone else's screen proves who they are as at sign-in: their own
 * password and, when their account has an authenticator app, its code (QA-AUTH-1). A wrong one
 * counts toward their account's lock, and a locked account cannot approve.
 *
 * <p>The approval box is also limited per person asking (QA-AUTH-3): after {@link
 * #REQUESTER_MAX_FAILURES} wrong tries within {@link #REQUESTER_WINDOW} the requester may not ask
 * again for a while, and the client address's sign-in limit applies too. Both counts live in the
 * database ({@link SharedWindows}), so every instance enforces them. The checks run outside any
 * outer transaction, so a counted failure is committed even though the request is refused.
 */
@Service
class ApproversImpl implements Approvers {

  static final int REQUESTER_MAX_FAILURES = 3;
  static final Duration REQUESTER_WINDOW = Duration.ofMinutes(15);
  private static final String REQUESTERS = "approval-requester";

  private final UserRepository users;
  private final MembershipRepository memberships;
  private final Passwords passwords;
  private final SignInGuard guard;
  private final AuthenticationServiceImpl authentication;
  private final TwoFactorServiceImpl twoFactor;
  private final SharedWindows windows;
  private final TransactionTemplate reads;
  private final TransactionTemplate writes;
  private final Clock clock;

  ApproversImpl(
      UserRepository users,
      MembershipRepository memberships,
      Passwords passwords,
      SignInGuard guard,
      AuthenticationServiceImpl authentication,
      TwoFactorServiceImpl twoFactor,
      SharedWindows windows,
      PlatformTransactionManager transactionManager,
      Clock clock) {
    this.users = users;
    this.memberships = memberships;
    this.passwords = passwords;
    this.guard = guard;
    this.authentication = authentication;
    this.twoFactor = twoFactor;
    this.windows = windows;
    this.reads = new TransactionTemplate(transactionManager);
    this.reads.setReadOnly(true);
    this.writes = new TransactionTemplate(transactionManager);
    this.clock = clock;
  }

  @Override
  public Approver verify(String login, String password, ClientInfo client) {
    return verify(login, password, null, client);
  }

  @Override
  public Approver verify(String login, String password, String code, ClientInfo client) {
    return verify(login, password, code, client, false);
  }

  @Override
  public Approver verify(
      String login, String password, String code, ClientInfo client, boolean allBranches) {
    ClientInfo from = client == null ? ClientInfo.UNKNOWN : client;
    UUID tenant = TenantContext.requireTenant();
    UUID requester = ExecutionContext.actor().uid();
    String requesterKey = tenant + "|" + requester;
    String normalised = login == null ? "" : login.trim().toLowerCase();
    Instant now = clock.instant();
    windows
        .lockedFor(REQUESTERS, requesterKey, now)
        .ifPresent(
            left -> {
              throw Refusal.locked(
                  "approval_attempts_locked",
                  "Too many wrong approvals from this screen; wait before asking a manager again.",
                  Math.max(1, left.toSeconds()));
            });
    guard.checkClient(from.ip(), now);
    User user =
        reads.execute(status -> users.findByEmail(normalised).filter(User::isActive).orElse(null));
    guard.checkAccount(user, normalised, from.ip(), now);
    boolean passwordRight = user != null && passwords.matches(password, user.getPasswordHash());
    if (passwordRight && user.isTwoFactorEnabled() && (code == null || code.isBlank())) {
      // A missing code is not a wrong guess (NIST SP 800-63B: count failed attempts, not
      // incomplete ones). The approval dialog asks for the code only after this answer, so counting
      // it cost a strike on every approval by a two-factor manager: the till locked after two and
      // the manager's account after five (QA-AUTH-7). A wrong password or code still counts.
      throw Refusal.invalid(
              "approver_code_required",
              "The approver's account uses an authenticator app: enter its code too.",
              "code")
          .with("codeRequired", true);
    }
    boolean codeRight =
        passwordRight
            && (!user.isTwoFactorEnabled()
                || Boolean.TRUE.equals(
                    writes.execute(
                        status ->
                            users
                                .findByUid(user.getUid())
                                .map(row -> twoFactor.confirmSecondFactor(row, code))
                                .orElse(false))));
    if (!passwordRight || !codeRight) {
      windows.fail(
          REQUESTERS,
          requesterKey,
          REQUESTER_MAX_FAILURES,
          REQUESTER_WINDOW,
          REQUESTER_WINDOW,
          now);
      boolean locked =
          authentication.recordFailure(
              user, normalised, from, now, passwordRight ? "approval_code" : "approval");
      if (locked) {
        throw guard.locked(guard.lockFor());
      }
      if (passwordRight) {
        throw Refusal.invalid("invalid_code", "That code is not right.", "code");
      }
      throw Refusal.invalid(
          "invalid_credentials", "The approver's sign-in or password is wrong.", "password");
    }
    return reads.execute(status -> approver(user, tenant, requester, allBranches));
  }

  private Approver approver(User user, UUID tenant, UUID requester, boolean allBranches) {
    if (user.getUid().equals(requester)) {
      // The owner alone, with nobody else who could approve here, approves their own request
      // after typing their password; it is recorded as a self-approval.
      if (selfApprovalAllowedHere(allBranches)) {
        return new Approver(user.getUid(), user.getName(), true);
      }
      throw Refusal.invalid(
          "approver_is_requester",
          "Someone else must approve: the person asking cannot approve their own action.",
          "login");
    }
    Optional<Membership> membership =
        memberships.findByUserUidAndTenantUid(user.getUid(), tenant).filter(Membership::isActive);
    UUID branch = ExecutionContext.branchUid().orElse(null);
    boolean may =
        membership.isPresent()
            && membership.get().getRole().getPermissions().contains(Permissions.APPROVALS_GRANT)
            && (branch == null
                || membership.get().isAllBranches()
                || membership.get().getBranchUids().contains(branch));
    if (!may) {
      throw Refusal.forbidden(
          "not_an_approver", user.getName() + " may not approve here (no Approve permission).");
    }
    if (allBranches && !membership.get().isAllBranches()) {
      // #131: a price that applies at every branch is approved by someone who works at every
      // branch, as only they may save one.
      throw Refusal.forbidden(
              tz.co.pharmacy.platform.kernel.AllBranches.REASON,
              user.getName()
                  + " may not approve this: it applies at every branch, and they work only at"
                  + " some.")
          .about("login");
    }
    return new Approver(user.getUid(), user.getName());
  }

  @Override
  @Transactional(readOnly = true)
  public boolean selfApprovalAllowed() {
    return selfApprovalAllowedHere(false);
  }

  @Override
  @Transactional(readOnly = true)
  public boolean selfApprovalAllowed(boolean allBranches) {
    return selfApprovalAllowedHere(allBranches);
  }

  @Override
  @Transactional(readOnly = true)
  public boolean worksAtEveryBranch(UUID userUid) {
    UUID tenant = TenantContext.tenantUid().orElse(null);
    return tenant != null
        && userUid != null
        && memberships
            .findByUserUidAndTenantUid(userUid, tenant)
            .filter(Membership::isActive)
            .filter(Membership::isAllBranches)
            .isPresent();
  }

  private boolean selfApprovalAllowedHere(boolean allBranches) {
    UUID tenant = TenantContext.tenantUid().orElse(null);
    if (tenant == null || ExecutionContext.current().isEmpty() || ExecutionContext.rootAdmin()) {
      return false;
    }
    UUID requester = ExecutionContext.actor().uid();
    UUID branch = ExecutionContext.branchUid().orElse(null);
    boolean owner =
        memberships
            .findByUserUidAndTenantUid(requester, tenant)
            .filter(Membership::isActive)
            .filter(ApproversImpl::isOwner)
            .isPresent();
    if (!owner) {
      return false;
    }
    List<UUID> others =
        memberships.findAllByTenantUidAndActiveTrue(tenant).stream()
            .filter(m -> !m.getUserUid().equals(requester))
            .filter(m -> mayApprove(m, branch) && (!allBranches || m.isAllBranches()))
            .map(Membership::getUserUid)
            .toList();
    return others.isEmpty() || users.findAllByUidIn(others).stream().noneMatch(User::isActive);
  }

  /** The pharmacy's owner: a member with the built-in Administrator role. */
  private static boolean isOwner(Membership membership) {
    return membership.getRole().isSystem() && "ADMIN".equals(membership.getRole().getCode());
  }

  private static boolean mayApprove(Membership membership, UUID branch) {
    return membership.getRole().getPermissions().contains(Permissions.APPROVALS_GRANT)
        && (branch == null
            || membership.isAllBranches()
            || membership.getBranchUids().contains(branch));
  }
}
