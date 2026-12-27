package tz.co.pharmacy.delivery.api.v1.purchasing;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tz.co.pharmacy.delivery.api.Access;
import tz.co.pharmacy.delivery.api.AccessScope;
import tz.co.pharmacy.delivery.api.ApiResponse;
import tz.co.pharmacy.delivery.api.Pages;
import tz.co.pharmacy.modules.catalogue.ports.inbound.CatalogueService;
import tz.co.pharmacy.modules.catalogue.ports.inbound.ProductView;
import tz.co.pharmacy.modules.purchasing.ports.inbound.SupplierPriceView;
import tz.co.pharmacy.modules.purchasing.ports.inbound.SupplierPrices;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.Refusal;

/** Each supplier's own price list, which their purchase orders start from. */
@RestController
@RequestMapping("/api/v1/suppliers/{supplierUid}/prices")
@RequiredArgsConstructor
public class SupplierPriceHandler {

  private final SupplierPrices prices;
  private final CatalogueService catalogue;

  /** {@code productUid} (repeatable) keeps only those products, as an order looks them up. */
  @GetMapping
  @Access(scope = AccessScope.TENANT, permission = "purchasing.view")
  public ApiResponse<Page<SupplierPriceView>> list(
      @PathVariable UUID supplierUid,
      @RequestParam(required = false) String q,
      @RequestParam(required = false) List<UUID> productUid,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer limit) {
    Page<SupplierPriceView> page = prices.list(supplierUid, q, productUid, Pages.of(cursor, limit));
    Map<UUID, ProductView> products =
        catalogue
            .products(page.items().stream().map(SupplierPriceView::productUid).toList())
            .stream()
            .collect(Collectors.toMap(ProductView::uid, Function.identity()));
    return ApiResponse.ok(
        page.map(price -> described(price, products.get(price.productUid()))),
        "Supplier prices retrieved");
  }

  @PutMapping("/{productUid}")
  @Access(scope = AccessScope.TENANT, permission = "purchasing.manage")
  public ApiResponse<SupplierPriceView> set(
      @PathVariable UUID supplierUid,
      @PathVariable UUID productUid,
      @RequestBody SupplierPriceRequest body) {
    if (body == null) {
      throw Refusal.malformed("A price is required.");
    }
    SupplierPriceView saved = prices.set(supplierUid, productUid, body.unitCost());
    return ApiResponse.ok(
        described(saved, catalogue.product(productUid).orElse(null)), "Supplier price saved");
  }

  @DeleteMapping("/{productUid}")
  @Access(scope = AccessScope.TENANT, permission = "purchasing.manage")
  public ApiResponse<Void> remove(@PathVariable UUID supplierUid, @PathVariable UUID productUid) {
    prices.remove(supplierUid, productUid);
    return ApiResponse.ok("Supplier price removed");
  }

  private static SupplierPriceView described(SupplierPriceView price, ProductView product) {
    return product == null ? price : price.of(product.name(), product.sku(), product.packSize());
  }

  public record SupplierPriceRequest(BigDecimal unitCost) {}
}
