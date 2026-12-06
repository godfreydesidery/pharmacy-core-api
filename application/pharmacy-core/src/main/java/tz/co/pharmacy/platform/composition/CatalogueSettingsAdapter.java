package tz.co.pharmacy.platform.composition;

import java.math.BigDecimal;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tz.co.pharmacy.modules.catalogue.ports.outbound.PricingSettings;
import tz.co.pharmacy.modules.tenancy.ports.inbound.SettingsService;

/**
 * Binds the catalogue's reads of tenancy: the deepest discount a till may give, the standard VAT
 * rate STANDARD products are sold at, and a branch's name.
 */
@Component
@RequiredArgsConstructor
class CatalogueSettingsAdapter implements PricingSettings {

  private final SettingsService settings;
  private final tz.co.pharmacy.modules.tenancy.ports.inbound.BranchService branches;

  @Override
  public BigDecimal maxDiscountPercent() {
    return settings.current().maxDiscountPercent();
  }

  @Override
  public BigDecimal standardVatRatePercent() {
    return settings.current().defaultTaxRatePercent();
  }

  @Override
  public String branchName(java.util.UUID branchUid) {
    return branchUid == null
        ? null
        : branches
            .find(branchUid)
            .map(tz.co.pharmacy.modules.tenancy.ports.inbound.BranchView::name)
            .orElse(null);
  }
}
