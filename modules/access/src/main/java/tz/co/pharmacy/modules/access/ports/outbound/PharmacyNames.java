package tz.co.pharmacy.modules.access.ports.outbound;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * The names of pharmacies, for the password rule: a password may not contain the name or code of a
 * pharmacy its owner belongs to (QA-AUTH-9b). Composition binds it to the tenant registry
 * (tenancy).
 */
public interface PharmacyNames {

  /**
   * The name, legal name and code of each of these pharmacies that exists, in any scope; none for
   * an unknown one.
   */
  List<String> of(Collection<UUID> tenantUids);
}
