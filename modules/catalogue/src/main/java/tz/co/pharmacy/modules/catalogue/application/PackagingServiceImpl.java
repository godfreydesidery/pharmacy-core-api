package tz.co.pharmacy.modules.catalogue.application;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tz.co.pharmacy.modules.catalogue.domain.FormulaItem;
import tz.co.pharmacy.modules.catalogue.domain.PackLink;
import tz.co.pharmacy.modules.catalogue.domain.Product;
import tz.co.pharmacy.modules.catalogue.persistence.FormulaItemRepository;
import tz.co.pharmacy.modules.catalogue.persistence.PackLinkRepository;
import tz.co.pharmacy.modules.catalogue.persistence.ProductRepository;
import tz.co.pharmacy.modules.catalogue.ports.inbound.PackagingService;
import tz.co.pharmacy.platform.kernel.Checks;
import tz.co.pharmacy.platform.kernel.Refusal;
import tz.co.pharmacy.platform.persistence.audit.AuditLog;

@Service
class PackagingServiceImpl implements PackagingService {

  private final PackLinkRepository links;
  private final FormulaItemRepository formulas;
  private final ProductRepository products;
  private final AuditLog audit;

  /**
   * QA-STOCK-3, owner's decision of 6 Dec 2026: the most units a pack may open into. A pack link
   * decides how many units a break bulk makes from one pack, so a nonsense number is refused.
   */
  private final int maxUnitsPerPack;

  PackagingServiceImpl(
      PackLinkRepository links,
      FormulaItemRepository formulas,
      ProductRepository products,
      AuditLog audit,
      @Value("${pharmacy.catalogue.max-units-per-pack:10000}") int maxUnitsPerPack) {
    this.links = links;
    this.formulas = formulas;
    this.products = products;
    this.audit = audit;
    this.maxUnitsPerPack = maxUnitsPerPack;
  }

  @Override
  @Transactional(readOnly = true)
  public List<PackLinkView> packLinks() {
    List<PackLink> all = links.findAllByOrderByIdAsc();
    Map<UUID, String> names =
        names(all.stream().flatMap(l -> Stream.of(l.getPackProductUid(), l.getUnitProductUid())));
    return all.stream().map(l -> view(l, names)).toList();
  }

  @Override
  @Transactional
  public PackLinkView savePackLink(UUID packProductUid, UUID unitProductUid, Integer unitsPerPack) {
    UUID pack = Checks.required(packProductUid, "packProductUid");
    UUID unit = Checks.required(unitProductUid, "unitProductUid");
    int units = unitsPerPack == null ? 0 : unitsPerPack;
    if (units < 2) {
      throw Refusal.invalid(
          "invalid_units_per_pack", "unitsPerPack must be at least 2.", "unitsPerPack");
    }
    if (units > maxUnitsPerPack) {
      throw Refusal.invalid(
              "units_per_pack_too_large",
              "A pack opens into at most " + maxUnitsPerPack + " units.",
              "unitsPerPack")
          .with("maxUnitsPerPack", maxUnitsPerPack)
          .with("unitsPerPack", units);
    }
    if (pack.equals(unit)) {
      throw Refusal.invalid(
          "same_product", "A pack and its unit must be different products.", "unitProductUid");
    }
    Map<UUID, String> names = names(Stream.of(pack, unit));
    if (!names.containsKey(pack) || !names.containsKey(unit)) {
      throw Refusal.invalid("product_not_found", "No such product.", "packProductUid");
    }
    Optional<PackLink> existing = links.findByUnitProductUid(unit);
    Map<String, Object> before = existing.map(this::described).orElse(null);
    PackLink link =
        existing
            .map(
                found -> {
                  found.change(pack, units);
                  return found;
                })
            .orElseGet(() -> links.save(new PackLink(pack, unit, units)));
    // Owner's decision of 6 Dec 2026: every change of a pack link (its pack, unit or units per
    // pack) is kept with who made it, before and after, the products named.
    Map<String, Object> after = described(link);
    if (!after.equals(before)) {
      audit.record("PACK_LINK_CHANGED", "PackLink", link.getUid(), before, after);
    }
    return view(link, names);
  }

  @Override
  @Transactional
  public void deletePackLink(UUID unitProductUid) {
    links
        .findByUnitProductUid(unitProductUid)
        .ifPresent(
            link -> {
              audit.record("PACK_LINK_REMOVED", "PackLink", link.getUid(), described(link), null);
              links.delete(link);
            });
  }

  /** A pack link as the audit trail keeps it: the products by name and code, and the units. */
  private Map<String, Object> described(PackLink link) {
    Map<UUID, Product> named =
        products.findByUidIn(List.of(link.getPackProductUid(), link.getUnitProductUid())).stream()
            .collect(Collectors.toMap(Product::getUid, product -> product));
    Map<String, Object> values = new java.util.LinkedHashMap<>();
    values.put("packProductUid", String.valueOf(link.getPackProductUid()));
    values.put("packProduct", label(named.get(link.getPackProductUid())));
    values.put("unitProductUid", String.valueOf(link.getUnitProductUid()));
    values.put("unitProduct", label(named.get(link.getUnitProductUid())));
    values.put("unitsPerPack", link.getUnitsPerPack());
    return values;
  }

  private static String label(Product product) {
    return product == null ? null : product.getName() + " (" + product.getSku() + ")";
  }

  @Override
  @Transactional(readOnly = true)
  public Optional<PackLinkView> packOf(UUID unitProductUid) {
    return links
        .findByUnitProductUid(unitProductUid)
        .map(l -> view(l, names(Stream.of(l.getPackProductUid(), l.getUnitProductUid()))));
  }

  @Override
  @Transactional(readOnly = true)
  public Map<UUID, PackLinkView> packsOf(java.util.Collection<UUID> unitProductUids) {
    if (unitProductUids == null || unitProductUids.isEmpty()) {
      return Map.of();
    }
    Map<UUID, PackLinkView> packs = new java.util.HashMap<>();
    for (PackLink l : links.findAllByUnitProductUidIn(unitProductUids)) {
      packs.put(l.getUnitProductUid(), view(l, Map.of()));
    }
    return packs;
  }

  @Override
  @Transactional(readOnly = true)
  public List<FormulaItemView> formula(UUID productUid) {
    List<FormulaItem> items = formulas.findByProductUidOrderByIdAsc(productUid);
    Map<UUID, String> names = names(items.stream().map(FormulaItem::getIngredientUid));
    return items.stream()
        .map(
            i ->
                new FormulaItemView(
                    i.getIngredientUid(), names.get(i.getIngredientUid()), i.getQuantity()))
        .toList();
  }

  @Override
  @Transactional
  public List<FormulaItemView> saveFormula(UUID productUid, List<FormulaItemCommand> items) {
    Checks.required(productUid, "productUid");
    if (products.findByUid(productUid).isEmpty()) {
      throw Refusal.notFound("product_not_found", "No such product.");
    }
    List<FormulaItemCommand> commands = items == null ? List.of() : items;
    Set<UUID> seen = new HashSet<>();
    List<FormulaItem> replacement = new ArrayList<>();
    for (int i = 0; i < commands.size(); i++) {
      FormulaItemCommand c = commands.get(i);
      String field = "items[" + i + "]";
      UUID ingredient = Checks.required(c.ingredientUid(), field + ".ingredientUid");
      BigDecimal quantity = Checks.required(c.quantity(), field + ".quantity");
      if (quantity.signum() <= 0) {
        throw Refusal.invalid("invalid_quantity", "quantity must be more than zero.", field);
      }
      if (ingredient.equals(productUid)) {
        throw Refusal.invalid("same_product", "A product cannot be its own ingredient.", field);
      }
      if (!seen.add(ingredient)) {
        throw Refusal.invalid("duplicate_item", "An ingredient appears twice.", field);
      }
      replacement.add(new FormulaItem(productUid, ingredient, quantity));
    }
    if (names(seen.stream()).size() != seen.size()) {
      throw Refusal.invalid("product_not_found", "No such ingredient.", "items");
    }
    formulas.deleteByProductUid(productUid);
    formulas.flush();
    formulas.saveAll(replacement);
    return formula(productUid);
  }

  private Map<UUID, String> names(Stream<UUID> uids) {
    List<UUID> list = uids.distinct().toList();
    if (list.isEmpty()) {
      return Map.of();
    }
    return products.findByUidIn(list).stream()
        .collect(Collectors.toMap(Product::getUid, Product::getName));
  }

  private static PackLinkView view(PackLink l, Map<UUID, String> names) {
    return new PackLinkView(
        l.getPackProductUid(),
        names.get(l.getPackProductUid()),
        l.getUnitProductUid(),
        names.get(l.getUnitProductUid()),
        l.getUnitsPerPack());
  }
}
