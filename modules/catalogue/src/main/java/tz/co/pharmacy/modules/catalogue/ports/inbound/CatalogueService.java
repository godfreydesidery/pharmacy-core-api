package tz.co.pharmacy.modules.catalogue.ports.inbound;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.PageQuery;

/** The current tenant's catalogue. */
public interface CatalogueService {

  List<CategoryView> categories();

  /** 409 duplicate_name when the tenant already has a category of that name, in any case. */
  CategoryView createCategory(CategoryCommand c);

  CategoryView changeCategory(UUID uid, CategoryCommand c);

  List<ManufacturerView> manufacturers();

  ManufacturerView createManufacturer(ManufacturerCommand c);

  ManufacturerView changeManufacturer(UUID uid, ManufacturerCommand c);

  /** Ordered by name, offset paging. */
  Page<ProductView> products(ProductFilter filter, PageQuery query);

  Optional<ProductView> product(UUID productUid);

  /** The product with this code, in any case. */
  Optional<ProductView> productByCode(String code);

  List<ProductView> products(Collection<UUID> productUids);

  /**
   * Publishes product.changed; 409 duplicate_sku or duplicate_gtin. A Normal Sale price of 0 needs
   * a manager (403 approval_required, DEEP_PRICE, amount 100, reference {@code "<name> (<code>):
   * Normal Sale 0.00"}); one below the cost price is saved with a {@code below_cost} warning.
   */
  ProductView createProduct(ProductCommand c);

  /**
   * 409 stale_version when {@code version} is not the product's; publishes product.changed. A
   * change of its dispensing class (schedule) needs a manager's approval (403 approval_required,
   * SCHEDULE_CHANGE; one approval covers a whole import) and is audited (SCHEDULE_CHANGED, before
   * and after).
   *
   * <p>QA-PRICE-3: raising the Normal Sale price ({@code sellingPrice}) so far that one of the
   * product's fixed prices in a switched-on plan (any quantity break) or one of its branch prices
   * ends up more than the pharmacy's maximum discount below the new price needs a manager, as
   * setting such a price does (403 approval_required, DEEP_PRICE; amount how far the deepest of
   * those prices is below the new Normal, in percent rounded up to the cent; reference {@code
   * "<name> (<code>): Normal Sale <new price>"}). A raise that leaves every such price within the
   * maximum needs none. #137: cutting it by more than the maximum discount in one save needs the
   * same approval (amount the cut in percent of the old price, rounded up to the cent), and setting
   * it to 0 too (amount 100); a smaller cut needs none. Changing it needs a person who works at
   * every branch (403 all_branches_required, field sellingPrice). A price below the cost price is
   * saved with a {@code below_cost} warning.
   *
   * <p>QA-PRICE-5: the product is held first ({@link #holdPrices}), so this check and a plan or
   * branch price set for it at the same moment run one after the other, each judged against what
   * the other saved.
   */
  ProductView changeProduct(UUID uid, ProductCommand c, boolean active, long version);

  /**
   * QA-PRICE-5: holds these products' prices until the current transaction ends: a save that
   * changes one of their Normal Sale prices, or a plan or branch price judged against it, waits
   * until then. The products are taken in one stable order, so a save that changes many (an import)
   * calls this once, with all of them, before its first change: holding them one by one in its own
   * order could deadlock with another such save. Products the pharmacy does not have are skipped.
   */
  void holdPrices(Collection<UUID> productUids);

  /**
   * #137: the highest Normal Sale price the product had within {@code within} up to now (its price
   * now and its price history's Normal changes in that time); null for an unknown product. A price
   * the requester has just lowered still counts at its old value for that time.
   */
  java.math.BigDecimal highestNormalPrice(UUID productUid, java.time.Duration within);

  /**
   * For an import (QA-PRICE-3, QA-IMP-2): from now to the end of the current transaction, the
   * approvals {@link #changeProduct} would ask product by product are collected and asked once by
   * {@link #requireChangesApproval()}, for exactly what the import changes:
   *
   * <ul>
   *   <li>SCHEDULE_CHANGE (amount 0): one approval for the changes to or from CONTROLLED, reference
   *       {@code N controlled: <name> (<code>): <before> → <after> and N more #<digest>}, and one
   *       for the other class changes, reference {@code <name> (<code>): <before> → <after> and N
   *       more #<digest>} (the first by code);
   *   <li>DEEP_PRICE: amount the deepest percent; reference the deepest product's, then "and N
   *       more", then {@code #<digest>}.
   * </ul>
   *
   * The digest covers every change the approval covers, so it never approves another file; the 403
   * lists them ({@code items}, {@code itemCount}). Fails closed: changes still unapproved at commit
   * are asked for then, and the commit is refused without their approval.
   */
  void approveChangesTogether();

  /**
   * The approvals of the changes collected since {@link #approveChangesTogether()} (403
   * approval_required); nothing when none needs one.
   */
  void requireChangesApproval();

  /**
   * The products of the controlled-drugs register, by name: every product CONTROLLED now or at any
   * time before (FRD-6), a page at a time (STD-7: the register is no longer one capped list).
   */
  tz.co.pharmacy.platform.kernel.Page<ProductView> controlledRegisterProducts(
      tz.co.pharmacy.platform.kernel.PageQuery query);

  /** Whether the product is CONTROLLED now or ever was. */
  boolean everControlled(UUID productUid);

  /**
   * Sells every STANDARD product of the pharmacy at its standard VAT rate (STD-2): the rate {@link
   * ProductView#taxRatePercent()} shows and checkout charges. Returns how many changed.
   *
   * <p>Applies the rate the pharmacy's settings hold when it runs, never a rate handed in: two
   * quick rate changes are applied in the background and may finish in either order, so the one
   * that runs last must still write the latest saved rate (QA-FIN-7). One pharmacy's runs take
   * turns, under a transaction-scoped lock, and each reads the settings after it holds the lock.
   */
  int applyStandardVatRate();
}
