package tz.co.pharmacy.platform.composition;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tz.co.pharmacy.modules.access.ports.outbound.PharmacyNames;
import tz.co.pharmacy.modules.tenancy.ports.inbound.TenantService;

/**
 * Binds the pharmacy names access's password rule refuses (QA-AUTH-9b) to the tenant registry; a
 * registry read in any scope. Tenancy is looked up when used: it counts users through access, so
 * the two would otherwise need each other to be built.
 */
@Component
class AccessPharmacyNamesAdapter implements PharmacyNames {

  private final ObjectProvider<TenantService> tenants;

  AccessPharmacyNamesAdapter(ObjectProvider<TenantService> tenants) {
    this.tenants = tenants;
  }

  @Override
  public List<String> of(Collection<UUID> tenantUids) {
    if (tenantUids == null || tenantUids.isEmpty()) {
      return List.of();
    }
    TenantService registry = tenants.getObject();
    Set<String> names = new LinkedHashSet<>();
    for (UUID tenantUid : new LinkedHashSet<>(tenantUids)) {
      if (tenantUid == null) {
        continue;
      }
      registry
          .find(tenantUid)
          .ifPresent(
              tenant -> {
                add(names, tenant.name());
                add(names, tenant.legalName());
                add(names, tenant.code());
              });
    }
    return List.copyOf(names);
  }

  private static void add(Set<String> names, String name) {
    if (name != null && !name.isBlank()) {
      names.add(name);
    }
  }
}
