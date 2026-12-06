package tz.co.pharmacy.modules.access.application;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tz.co.pharmacy.modules.access.domain.Membership;
import tz.co.pharmacy.modules.access.domain.User;
import tz.co.pharmacy.modules.access.persistence.MembershipRepository;
import tz.co.pharmacy.modules.access.ports.outbound.PharmacyNames;
import tz.co.pharmacy.platform.persistence.TenantContext;

/**
 * Whose a new password is, for the password rule (QA-AUTH-9b): the person's display name and the
 * names and codes of the pharmacies they belong to, which the password may not contain. The
 * pharmacy names come from the tenant registry through {@link PharmacyNames}; without it (a module
 * test) only the person's name is known.
 */
@Component
class PasswordOwners {

  private final MembershipRepository memberships;
  private final ObjectProvider<PharmacyNames> pharmacies;
  private final TransactionTemplate reads;

  PasswordOwners(
      MembershipRepository memberships,
      ObjectProvider<PharmacyNames> pharmacies,
      PlatformTransactionManager transactionManager) {
    this.memberships = memberships;
    this.pharmacies = pharmacies;
    this.reads = new TransactionTemplate(transactionManager);
    this.reads.setReadOnly(true);
  }

  /**
   * An existing account: its display name and every pharmacy it is a member of (its own memberships
   * are visible to it in every tenant) or, for a managed login, is managed by. Call it outside a
   * transaction, so the read runs as the user.
   */
  Passwords.Owner of(User user) {
    if (user == null) {
      return Passwords.Owner.NONE;
    }
    Set<UUID> tenants = new LinkedHashSet<>();
    if (user.getManagedByTenantUid() != null) {
      tenants.add(user.getManagedByTenantUid());
    }
    List<UUID> joined =
        TenantContext.callAsUser(
            user.getUid(),
            () ->
                reads.execute(
                    status ->
                        memberships.findAllByUserUid(user.getUid()).stream()
                            .map(Membership::getTenantUid)
                            .toList()));
    if (joined != null) {
      tenants.addAll(joined);
    }
    return Passwords.Owner.person(user.getName()).with(names(tenants));
  }

  /**
   * An account being made: the display name given in the request and the pharmacy it is made in
   * ({@code tenantUid}, null for none).
   */
  Passwords.Owner forNew(String name, UUID tenantUid) {
    Passwords.Owner owner = Passwords.Owner.person(name);
    return tenantUid == null ? owner : owner.with(names(Set.of(tenantUid)));
  }

  private List<String> names(Set<UUID> tenants) {
    if (tenants.isEmpty()) {
      return List.of();
    }
    PharmacyNames registry = pharmacies.getIfAvailable();
    return registry == null ? List.of() : registry.of(tenants);
  }
}
