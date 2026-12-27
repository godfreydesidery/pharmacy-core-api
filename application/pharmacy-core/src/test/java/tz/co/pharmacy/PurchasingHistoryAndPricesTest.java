package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;

/**
 * The everyday purchasing lists let finished documents go (cancelled at once, received after 12
 * hours) while the history keeps every one of them, and each supplier has a price list of their own
 * (owner's request of 27 Dec 2026).
 */
class PurchasingHistoryAndPricesTest extends IntegrationTest {

  @Autowired private DataSource dataSource;

  private String tenant;
  private Api admin;
  private Api till;
  private String kariakoo;
  private String msimbazi;
  private String panadol;
  private String amoxil;

  @BeforeEach
  void pharmacy() {
    String[] made = register();
    tenant = made[0];
    admin = signedIn(made);
    till = atBranch(admin, tenant);
    kariakoo = supplier(admin, "Kariakoo Pharma");
    msimbazi = supplier(admin, "Msimbazi Medics");
    panadol = product(admin, "Panadol 500mg");
    amoxil = product(admin, "Amoxil 250mg");
  }

  // ----------------------------------------------------------------- the everyday lists

  @Test
  @DisplayName("the everyday order list drops cancelled orders and those received 12 hours ago")
  void everydayOrders() {
    Response open = order(10);
    Response partly = order(10);
    Response justIn = order(5);
    Response longIn = order(5);
    Response cancelled = order(5);
    String partReceipt = receive(partly, 4);
    receive(justIn, 5);
    String oldReceipt = receive(longIn, 5);
    till.post("/api/v1/purchase-orders/" + cancelled.string("$.data.uid") + "/cancel", "{}")
        .expect(200);
    age(oldReceipt, "12 hours 1 minute");
    age(partReceipt, "3 days");

    assertThat(orders("recent=true"))
        .containsExactlyInAnyOrder(number(open), number(partly), number(justIn));
    // Chosen by status, the same rule holds.
    assertThat(orders("recent=true&status=CANCELLED")).isEmpty();
    assertThat(orders("recent=true&status=RECEIVED")).containsExactly(number(justIn));
    // Nothing is deleted: without the filter, and one by one, every order is still there.
    assertThat(orders("limit=50")).hasSize(5);
    till.get("/api/v1/purchase-orders/" + longIn.string("$.data.uid")).expect(200);
    till.get("/api/v1/purchase-orders/" + cancelled.string("$.data.uid")).expect(200);

    // An order received in two parts stays until 12 hours after the last of them.
    age(receive(partly, 6), "11 hours 58 minutes");
    assertThat(orders("recent=true&status=RECEIVED"))
        .containsExactlyInAnyOrder(number(justIn), number(partly));
  }

  @Test
  @DisplayName("the everyday receipt list keeps 12 hours, the history every receipt")
  void everydayReceipts() {
    String fresh = receive(order(5), 5);
    String old = receive(order(5), 5);
    age(old, "12 hours 1 minute");

    assertThat(receipts("recent=true")).containsExactly(fresh);
    assertThat(receipts("limit=50")).containsExactlyInAnyOrder(fresh, old);
  }

  @Test
  @DisplayName("the history covers whole days of the pharmacy's own time zone")
  void historyByDay() throws SQLException {
    ZoneId dar = ZoneId.of("Africa/Dar_es_Salaam");
    Response first = order(5);
    Response last = order(5);
    Response after = order(5);
    // The first and last minutes of 3 to 4 March in Dar es Salaam (UTC+3), and the one after.
    stamp("purchase_orders", first.string("$.data.uid"), "2026-03-03T00:00:00+03:00");
    stamp("purchase_orders", last.string("$.data.uid"), "2026-03-04T23:59:59+03:00");
    stamp("purchase_orders", after.string("$.data.uid"), "2026-03-05T00:00:00+03:00");
    assertThat(orders("from=2026-03-03&to=2026-03-04"))
        .containsExactlyInAnyOrder(number(first), number(last));
    assertThat(orders("from=2026-03-05")).containsExactly(number(after));
    assertThat(orders("to=2026-03-03")).containsExactly(number(first));

    String receipt = receive(after, 5);
    stamp("goods_receipts", receipt, "2026-03-05T00:30:00+03:00");
    assertThat(receipts("from=2026-03-05&to=2026-03-05")).containsExactly(receipt);
    assertThat(receipts("from=2026-03-04&to=2026-03-04")).isEmpty();
    String today = LocalDate.now(dar).toString();
    assertThat(receipts("from=" + today + "&to=" + today)).isEmpty();

    for (String path : List.of("purchase-orders", "goods-receipts")) {
      Response refused = till.get("/api/v1/" + path + "?from=2026-03-05&to=2026-03-04").expect(422);
      assertThat(refused.string("$.reason")).isEqualTo("invalid_period");
    }
  }

  // ----------------------------------------------------------------- the printed receipt

  @Test
  @DisplayName("a receipt says what was ordered and names who received it, for its printed copy")
  void receiptForPrinting() {
    Response order = order(10);
    Response receipt = till.get("/api/v1/goods-receipts/" + receive(order, 4)).expect(200);
    assertThat(receipt.string("$.data.purchaseOrderNumber")).isEqualTo(number(order));
    assertThat(receipt.read("$.data.lines[0].orderedQuantity", Integer.class)).isEqualTo(10);
    assertThat(receipt.read("$.data.lines[0].quantity", Integer.class)).isEqualTo(4);
    assertThat(receipt.string("$.data.createdByName")).isEqualTo("Admin");

    Response direct =
        till.post(
                "/api/v1/goods-receipts",
                "{\"supplierUid\":\"%s\",\"lines\":[%s]}".formatted(kariakoo, line(3)))
            .expect(201);
    Response read = till.get("/api/v1/goods-receipts/" + direct.string("$.data.uid")).expect(200);
    assertThat(read.read("$.data.lines[0].orderedQuantity", Object.class)).isNull();
  }

  // ----------------------------------------------------------------- supplier price lists

  @Test
  @DisplayName("each supplier has their own price for a product: set, changed, found and removed")
  void supplierPrices() {
    price(kariakoo, panadol, "120.50").expect(200);
    price(msimbazi, panadol, "95").expect(200);
    price(kariakoo, amoxil, "300").expect(200);

    assertThat(costs(kariakoo, "productUid=" + panadol)).containsExactly(120.5);
    assertThat(costs(msimbazi, "productUid=" + panadol + "&productUid=" + amoxil))
        .containsExactly(95.0);
    assertThat(costs(kariakoo, "q=AMOX")).containsExactly(300.0);
    Response list = admin.get(prices(kariakoo) + "?q=panadol").expect(200);
    assertThat(list.string("$.data.items[0].productName")).isEqualTo("Panadol 500mg");
    assertThat(list.string("$.data.items[0].packSize")).isEqualTo("Box of 100");

    // Again for the same product changes it: one price per supplier and product.
    price(kariakoo, panadol, "130").expect(200);
    assertThat(costs(kariakoo, "limit=50")).containsExactlyInAnyOrder(130.0, 300.0);
    assertThat(costs(msimbazi, "limit=50")).containsExactly(95.0);

    // Receiving at another cost is not an agreement on a new price.
    receive(order(5), 5);
    assertThat(costs(kariakoo, "productUid=" + panadol)).containsExactly(130.0);

    admin.delete(prices(kariakoo) + "/" + panadol).expect(200);
    admin.delete(prices(kariakoo) + "/" + panadol).expect(200);
    assertThat(costs(kariakoo, "limit=50")).containsExactly(300.0);

    List<String> actions =
        admin.get("/api/v1/audit?limit=50").expect(200).json().read("$.data.items[*].action");
    assertThat(actions).filteredOn("SUPPLIER_PRICE_CHANGED"::equals).hasSize(4);
    assertThat(actions).filteredOn("SUPPLIER_PRICE_REMOVED"::equals).hasSize(1);
  }

  @Test
  @DisplayName("a price needs a supplier, a product and an amount that is not negative")
  void refusesBadPrices() {
    String nobody = "00000000-0000-7000-8000-000000000001";
    assertThat(price(nobody, panadol, "10").expect(422).string("$.reason"))
        .isEqualTo("supplier_not_found");
    assertThat(price(kariakoo, nobody, "10").expect(422).string("$.reason"))
        .isEqualTo("product_not_found");
    price(kariakoo, panadol, "-1").expect(422);
    price(kariakoo, panadol, "null").expect(422);
    assertThat(costs(kariakoo, "limit=50")).isEmpty();
  }

  @Test
  @DisplayName("one pharmacy never sees or changes another's supplier prices")
  void pricesApart() {
    price(kariakoo, panadol, "120").expect(200);
    Api other = signedIn(register());

    assertThat(
            other
                .get(prices(kariakoo) + "?limit=50")
                .expect(200)
                .read("$.data.items.length()", Integer.class))
        .isZero();
    other.put(prices(kariakoo) + "/" + panadol, "{\"unitCost\":1}").expect(422);
    other.delete(prices(kariakoo) + "/" + panadol).expect(200);
    assertThat(costs(kariakoo, "limit=50")).containsExactly(120.0);
  }

  @Test
  @DisplayName("reorder suggestions cost a product at its supplier's price list")
  void reorderAtListedPrice() {
    receive(order(5), 5);
    String suggested = "$.data.groups[0].lines[?(@.productUid == '" + panadol + "')].unitCost";
    List<Number> before =
        till.get("/api/v1/reorder-suggestions").expect(200).json().read(suggested);
    assertThat(before).extracting(Number::doubleValue).containsExactly(100.0);

    price(kariakoo, panadol, "88").expect(200);
    List<Number> now = till.get("/api/v1/reorder-suggestions").expect(200).json().read(suggested);
    assertThat(now).extracting(Number::doubleValue).containsExactly(88.0);
  }

  // ----------------------------------------------------------------- helpers

  /** A pharmacy of its own: its uid and its administrator's email. */
  private String[] register() {
    Api anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "PH" + TestCodes.letters(4);
    String email = code.toLowerCase() + "@test.local";
    String uid =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"History %s","legalName":"History %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Admin","email":"%s","password":"Mnazi#2026x-strong"}}
                """
                    .formatted(code, code, code, email))
            .expect(201)
            .string("$.data.uid");
    return new String[] {uid, email};
  }

  private Api signedIn(String[] pharmacy) {
    Api anonymous = api();
    return anonymous.as(anonymous.signIn(pharmacy[1], "Mnazi#2026x-strong")).in(pharmacy[0], null);
  }

  private static Api atBranch(Api admin, String tenant) {
    return admin.in(
        tenant,
        admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid"));
  }

  private static String supplier(Api at, String name) {
    return at.post(
            "/api/v1/suppliers", "{\"name\":\"%s\",\"paymentTerms\":\"NET_30\"}".formatted(name))
        .expect(201)
        .string("$.data.uid");
  }

  private static String product(Api at, String name) {
    return at.post(
            "/api/v1/products",
            """
            {"name":"%s","genericName":"Generic","dosageForm":"TABLET","packSize":"Box of 100",
             "schedule":"OTC","sellingPrice":200,"costPrice":100,"taxRatePercent":0,
             "reorderLevel":50}
            """
                .formatted(name))
        .expect(201)
        .string("$.data.uid");
  }

  private Response order(int quantity) {
    return till.post(
            "/api/v1/purchase-orders",
            """
            {"supplierUid":"%s","lines":[{"productUid":"%s","quantity":%d,"unitCost":100}]}
            """
                .formatted(kariakoo, panadol, quantity))
        .expect(201);
  }

  private String line(int quantity) {
    return """
        {"productUid":"%s","batchNumber":"B1","expiryDate":"%s","quantity":%d,"unitCost":100}
        """
        .formatted(panadol, LocalDate.now().plusYears(1), quantity);
  }

  /** Receives against the order; the receipt's uid. */
  private String receive(Response order, int quantity) {
    return till.post(
            "/api/v1/goods-receipts",
            "{\"purchaseOrderUid\":\"%s\",\"supplierUid\":\"%s\",\"lines\":[%s]}"
                .formatted(order.string("$.data.uid"), kariakoo, line(quantity)))
        .expect(201)
        .string("$.data.uid");
  }

  private static String number(Response order) {
    return order.string("$.data.number");
  }

  private List<String> orders(String query) {
    return till.get("/api/v1/purchase-orders?" + query)
        .expect(200)
        .json()
        .read("$.data.items[*].number");
  }

  private List<String> receipts(String query) {
    return till.get("/api/v1/goods-receipts?" + query)
        .expect(200)
        .json()
        .read("$.data.items[*].uid");
  }

  private static String prices(String supplier) {
    return "/api/v1/suppliers/" + supplier + "/prices";
  }

  private Response price(String supplier, String product, String unitCost) {
    return admin.put(prices(supplier) + "/" + product, "{\"unitCost\":" + unitCost + "}");
  }

  private List<Double> costs(String supplier, String query) {
    List<Number> costs =
        admin
            .get(prices(supplier) + "?" + query)
            .expect(200)
            .json()
            .read("$.data.items[*].unitCost");
    return costs.stream().map(Number::doubleValue).toList();
  }

  /** Makes the goods receipt {@code interval} old. */
  private void age(String receipt, String interval) {
    try {
      update(
          "update purchasing.goods_receipts set created_at = now() - ?::interval where uid = ?::uuid",
          interval,
          receipt);
    } catch (SQLException exception) {
      throw new IllegalStateException(exception);
    }
  }

  private void stamp(String table, String uid, String at) throws SQLException {
    update(
        "update purchasing." + table + " set created_at = ?::timestamptz where uid = ?::uuid",
        at,
        uid);
  }

  private void update(String sql, String value, String uid) throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement scope =
              connection.prepareStatement("select set_config('pharmacy.tenant_uid', ?, true)");
          PreparedStatement change = connection.prepareStatement(sql)) {
        scope.setString(1, tenant);
        scope.execute();
        change.setString(1, value);
        change.setString(2, uid);
        assertThat(change.executeUpdate()).isEqualTo(1);
      }
      connection.commit();
    }
  }
}
