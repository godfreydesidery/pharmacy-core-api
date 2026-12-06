package tz.co.pharmacy.delivery.api;

import java.util.List;
import java.util.Set;
import tz.co.pharmacy.delivery.api.Spreadsheet.Column;
import tz.co.pharmacy.platform.kernel.ExecutionContext;

/**
 * What the pharmacy paid is for those who hold {@value #PERMISSION} (QA-AUTH-5, owner's decision of
 * 29 Nov 2026): cost prices, batch unit costs, the stock's value at cost, cost of sales, margins
 * and profit. Everyone else (the built-in Cashier) gets the same answers without those fields, and
 * the exports without those columns.
 */
public final class CostFields {

  /** The permission that shows cost. */
  public static final String PERMISSION = "inventory.cost";

  /** The JSON property names that carry cost, wherever they appear in an answer. */
  public static final Set<String> NAMES =
      Set.of(
          "costPrice",
          "unitCost",
          "baseUnitCost",
          "outputUnitCost",
          "averageCost",
          "costValue",
          "cost",
          "totalCost",
          "costOfSales",
          "costAtRisk",
          "stockAtCost",
          "profit",
          "grossProfit",
          "netProfit",
          "margin",
          "marginPercent",
          "purchases",
          // Stock and receipt lines at cost 0 (owner's decision of 6 Dec 2026) say what was paid.
          "noCost",
          "noCostLines",
          "noCostQuantity",
          "noCostBatches");

  /** The export columns (by English header) that carry cost. */
  private static final Set<String> COLUMNS = Set.of("Cost", "Cost value", "Unit cost", "Profit");

  private CostFields() {}

  /** Whether the caller may see cost. */
  public static boolean visible() {
    return ExecutionContext.permits(PERMISSION);
  }

  /** The columns the caller may see: without the cost ones when cost is hidden from them. */
  public static <T> List<Column<T>> columns(List<Column<T>> columns) {
    return visible()
        ? columns
        : columns.stream().filter(column -> !COLUMNS.contains(column.en())).toList();
  }
}
