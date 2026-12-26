package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;

/**
 * Receiving against a chosen order: the receiving page finds the orders still awaiting goods by
 * number or supplier, and a delivery may come in parts and in several batches of one product.
 */
class ReceiveAgainstOrderTest extends IntegrationTest {

  private Api admin;
  private Api till;
  private String kariakoo;
  private String msimbazi;
  private String product;

  @BeforeEach
  void pharmacy() {
    Api anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "RO" + TestCodes.letters(4);
    String email = code.toLowerCase() + "@test.local";
    String tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Orders %s","legalName":"Orders %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Admin","email":"%s","password":"Mnazi#2026x-strong"}}
                """
                    .formatted(code, code, code, email))
            .expect(201)
            .string("$.data.uid");
    admin = anonymous.as(anonymous.signIn(email, "Mnazi#2026x-strong")).in(tenant, null);
    String branch =
        admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    till = admin.in(tenant, branch);
    kariakoo = supplier("Kariakoo Pharma");
    msimbazi = supplier("Msimbazi Medics");
    product =
        admin
            .post(
                "/api/v1/products",
                """
                {"name":"Paracetamol 500mg","genericName":"Paracetamol","dosageForm":"TABLET",
                 "packSize":"Box of 100","schedule":"OTC","sellingPrice":200,"costPrice":100,"taxRatePercent":0}
                """)
            .expect(201)
            .string("$.data.uid");
  }

  @Test
  @DisplayName("only orders awaiting goods are offered, found by number or supplier in any case")
  void findsOrdersAwaitingGoods() {
    Response ordered = order(kariakoo, 10);
    Response partly = order(msimbazi, 10);
    Response full = order(kariakoo, 5);
    Response cancelled = order(kariakoo, 5);
    receive(partly, msimbazi, line("B1", 4)).expect(201);
    receive(full, kariakoo, line("B2", 5)).expect(201);
    till.post(
            "/api/v1/purchase-orders/" + cancelled.string("$.data.uid") + "/cancel",
            "{\"reason\":\"Not needed\"}")
        .expect(200);

    assertThat(numbers("awaitingGoods=true"))
        .containsExactlyInAnyOrder(number(ordered), number(partly));
    assertThat(numbers("awaitingGoods=true&q=MSIMBAZI")).containsExactly(number(partly));
    assertThat(numbers("awaitingGoods=true&q=" + number(ordered).toLowerCase()))
        .containsExactly(number(ordered));
    assertThat(numbers("awaitingGoods=true&q=" + number(full))).isEmpty();
    // Without the filter, every order as before.
    assertThat(numbers("limit=50")).hasSize(4);
  }

  @Test
  @DisplayName("a delivery in two batches, then the rest: stock and the order follow each receipt")
  void receivesInPartsAndBatches() {
    Response order = order(kariakoo, 10);
    receive(order, kariakoo, line("B1", 4) + "," + line("B2", 3)).expect(201);

    Response partly = read(order);
    assertThat(partly.string("$.data.status")).isEqualTo("PARTIALLY_RECEIVED");
    assertThat(partly.read("$.data.lines[0].receivedQuantity", Integer.class)).isEqualTo(7);
    assertThat(inBatch("B1")).isEqualTo(4);
    assertThat(inBatch("B2")).isEqualTo(3);

    // Split over two batches or not, no more than is outstanding: nothing is taken in.
    Response tooMany = receive(order, kariakoo, line("B3", 2) + "," + line("B4", 2)).expect(422);
    assertThat(tooMany.string("$.reason")).isEqualTo("over_receipt");
    assertThat(read(order).read("$.data.lines[0].receivedQuantity", Integer.class)).isEqualTo(7);

    receive(order, kariakoo, line("B1", 3)).expect(201);
    assertThat(read(order).string("$.data.status")).isEqualTo("RECEIVED");
    assertThat(inBatch("B1")).isEqualTo(7);
  }

  @Test
  @DisplayName("an order names who placed it, for its printed copy, next to their sign-in")
  void namesWhoPlacedIt() {
    Response placed = order(kariakoo, 10);
    assertThat(placed.string("$.data.createdByName")).isEqualTo("Admin");
    assertThat(read(placed).string("$.data.createdByName")).isEqualTo("Admin");
    assertThat(read(placed).string("$.data.createdBy")).endsWith("@test.local");
    List<String> listed =
        till.get("/api/v1/purchase-orders")
            .expect(200)
            .json()
            .read("$.data.items[*].createdByName");
    assertThat(listed).containsExactly("Admin");
  }

  @Test
  @DisplayName("an order's lines carry their products' pack size, for its printed copy")
  void givesPackSizes() {
    Response placed = order(kariakoo, 10);
    assertThat(placed.string("$.data.lines[0].packSize")).isEqualTo("Box of 100");
    assertThat(read(placed).string("$.data.lines[0].packSize")).isEqualTo("Box of 100");
  }

  private String supplier(String name) {
    return admin
        .post("/api/v1/suppliers", "{\"name\":\"%s\",\"paymentTerms\":\"NET_30\"}".formatted(name))
        .expect(201)
        .string("$.data.uid");
  }

  private Response order(String supplier, int quantity) {
    return till.post(
            "/api/v1/purchase-orders",
            """
            {"supplierUid":"%s","lines":[{"productUid":"%s","quantity":%d,"unitCost":100}]}
            """
                .formatted(supplier, product, quantity))
        .expect(201);
  }

  private String line(String batch, int quantity) {
    return """
        {"productUid":"%s","batchNumber":"%s","expiryDate":"%s","quantity":%d,"unitCost":100}
        """
        .formatted(product, batch, LocalDate.now().plusYears(1), quantity);
  }

  private Response receive(Response order, String supplier, String lines) {
    return till.post(
        "/api/v1/goods-receipts",
        "{\"purchaseOrderUid\":\"%s\",\"supplierUid\":\"%s\",\"lines\":[%s]}"
            .formatted(order.string("$.data.uid"), supplier, lines));
  }

  private Response read(Response order) {
    return till.get("/api/v1/purchase-orders/" + order.string("$.data.uid")).expect(200);
  }

  private static String number(Response order) {
    return order.string("$.data.number");
  }

  private List<String> numbers(String query) {
    return till.get("/api/v1/purchase-orders?" + query)
        .expect(200)
        .json()
        .read("$.data.items[*].number");
  }

  private int inBatch(String batch) {
    List<Integer> quantities =
        till.get("/api/v1/stock/" + product + "/batches")
            .expect(200)
            .json()
            .read("$.data[?(@.batchNumber == '" + batch + "')].quantity");
    return quantities.stream().mapToInt(Integer::intValue).sum();
  }
}
