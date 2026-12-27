package tz.co.pharmacy.modules.purchasing.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import tz.co.pharmacy.platform.persistence.TenantEntity;

/** What one unit of a product costs from one supplier, in the base currency. */
@Entity
@Table(name = "supplier_prices", schema = "purchasing")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SupplierPrice extends TenantEntity {

  @Column(nullable = false, updatable = false)
  private UUID supplierUid;

  @Column(nullable = false, updatable = false)
  private UUID productUid;

  /** The product's name when the price was last set, to search the list by. */
  @Column(nullable = false)
  private String productName;

  @Column(nullable = false)
  private BigDecimal unitCost;

  public SupplierPrice(UUID supplierUid, UUID productUid, String productName, BigDecimal unitCost) {
    this.supplierUid = supplierUid;
    this.productUid = productUid;
    this.productName = productName;
    this.unitCost = unitCost;
  }

  public void change(String productName, BigDecimal unitCost) {
    this.productName = productName;
    this.unitCost = unitCost;
  }
}
