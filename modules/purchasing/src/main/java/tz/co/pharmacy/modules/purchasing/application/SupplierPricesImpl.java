package tz.co.pharmacy.modules.purchasing.application;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tz.co.pharmacy.modules.purchasing.domain.SupplierPrice;
import tz.co.pharmacy.modules.purchasing.persistence.SupplierPriceRepository;
import tz.co.pharmacy.modules.purchasing.ports.inbound.SupplierPriceView;
import tz.co.pharmacy.modules.purchasing.ports.inbound.SupplierPrices;
import tz.co.pharmacy.modules.purchasing.ports.outbound.PurchasingDirectory;
import tz.co.pharmacy.platform.kernel.Amounts;
import tz.co.pharmacy.platform.kernel.Checks;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;
import tz.co.pharmacy.platform.persistence.Keyset;
import tz.co.pharmacy.platform.persistence.Specs;
import tz.co.pharmacy.platform.persistence.audit.AuditLog;

@Service
@RequiredArgsConstructor
class SupplierPricesImpl implements SupplierPrices {

  private final SupplierPriceRepository prices;
  private final PurchasingDirectory directory;
  private final AuditLog audit;

  @Override
  @Transactional(readOnly = true)
  public Page<SupplierPriceView> list(
      UUID supplierUid, String text, Collection<UUID> productUids, PageQuery query) {
    return Keyset.page(
        prices,
        Specs.<SupplierPrice>equal("supplierUid", Checks.required(supplierUid, "supplierUid"))
            .and(Specs.in("productUid", productUids))
            .and(Specs.containsAny(text, "productName")),
        query,
        SupplierPricesImpl::view);
  }

  @Override
  @Transactional
  public SupplierPriceView set(UUID supplierUid, UUID productUid, BigDecimal unitCost) {
    BigDecimal cost =
        Amounts.money(Checks.notNegative(Checks.required(unitCost, "unitCost"), "unitCost"));
    String supplier = directory.supplierName(Checks.required(supplierUid, "supplierUid"));
    String product = directory.productName(Checks.required(productUid, "productUid"));
    Optional<SupplierPrice> existing =
        prices.findBySupplierUidAndProductUid(supplierUid, productUid);
    Map<String, Object> before = existing.map(price -> described(supplier, price)).orElse(null);
    SupplierPrice price =
        existing.orElseGet(() -> new SupplierPrice(supplierUid, productUid, product, cost));
    price.change(product, cost);
    // Flushed, so the answer says who changed it and when.
    prices.saveAndFlush(price);
    Map<String, Object> after = described(supplier, price);
    if (!after.equals(before)) {
      audit.record("SUPPLIER_PRICE_CHANGED", "SupplierPrice", price.getUid(), before, after);
    }
    return view(price);
  }

  @Override
  @Transactional
  public void remove(UUID supplierUid, UUID productUid) {
    prices
        .findBySupplierUidAndProductUid(supplierUid, productUid)
        .ifPresent(
            price -> {
              prices.delete(price);
              audit.record(
                  "SUPPLIER_PRICE_REMOVED",
                  "SupplierPrice",
                  price.getUid(),
                  described(directory.supplierName(supplierUid), price),
                  null);
            });
  }

  private static Map<String, Object> described(String supplier, SupplierPrice price) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("supplier", supplier);
    out.put("product", price.getProductName());
    out.put("unitCost", price.getUnitCost().setScale(2, Amounts.ROUNDING).toPlainString());
    return out;
  }

  private static SupplierPriceView view(SupplierPrice price) {
    boolean changed = price.getUpdatedAt() != null;
    return new SupplierPriceView(
        price.getUid(),
        price.getSupplierUid(),
        price.getProductUid(),
        price.getProductName(),
        null,
        null,
        price.getUnitCost(),
        changed ? price.getUpdatedAt() : price.getCreatedAt(),
        changed ? price.getUpdatedBy() : price.getCreatedBy());
  }
}
