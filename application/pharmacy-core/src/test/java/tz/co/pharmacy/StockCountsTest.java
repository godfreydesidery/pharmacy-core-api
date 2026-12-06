package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;
import tz.co.pharmacy.support.Staff;

/** Stock-takes: a count sheet of the branch, recorded counts, and posting the differences. */
class StockCountsTest extends IntegrationTest {

  private static final String OWNER_PASSWORD = "Admin#2026x-strong";
  private static final String MANAGER_PASSWORD = "Manager#2026x-strong";

  @Test
  @DisplayName("a stock-take lists every batch, values the differences and posts corrections once")
  void stockTake() {
    Api anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "SC" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    String email = code.toLowerCase() + "@test.local";
    String tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Count %s","legalName":"Count %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Admin","email":"%s","password":"Admin#2026x-strong"}}
                """
                    .formatted(code, code, code, email))
            .expect(201)
            .string("$.data.uid");
    Api admin = anonymous.as(anonymous.signIn(email, "Admin#2026x-strong")).in(tenant, null);
    String branch =
        admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    Api hq = admin.in(tenant, branch);

    String amox =
        admin
            .post(
                "/api/v1/products",
                """
                {"name":"Amoxicillin 500mg","genericName":"Amoxicillin","dosageForm":"CAPSULE",
                 "schedule":"OTC","sellingPrice":300,"costPrice":120}
                """)
            .expect(201)
            .string("$.data.uid");
    hq.post(
            "/api/v1/stock/opening",
            """
            {"productUid":"%s","batchNumber":"AM-1","expiryDate":"%s","quantity":50,"unitCost":120}
            """
                .formatted(amox, LocalDate.now().plusMonths(12)))
        .expect(201);
    // More lines to order: an earlier-expiring Amoxicillin batch, and two more products, one
    // named in lower case (the sheet sorts by name in any case, then expiry, then batch).
    opening(hq, amox, "AM-9", LocalDate.now().plusMonths(3));
    opening(hq, product(admin, "Zinc 20mg"), "ZN-1", LocalDate.now().plusMonths(8));
    opening(hq, product(admin, "amlodipine 5mg"), "AL-1", LocalDate.now().plusMonths(8));

    Response started = hq.post("/api/v1/stock-counts", "{\"note\":\"Month end\"}").expect(201);
    String count = started.string("$.data.uid");
    assertThat(started.string("$.data.number")).startsWith("CNT");
    assertThat(started.read("$.data.lines", Integer.class)).isEqualTo(4);
    List<String> sheet = List.of("AL-1", "AM-9", "AM-1", "ZN-1");
    assertThat(started.json().read("$.data.items[*].batchNumber", List.class)).isEqualTo(sheet);
    // FRD-12: the sheet is blind; the reviewer (inventory.adjust) sees what is expected.
    assertThat(started.read("$.data.blind", Boolean.class)).isTrue();
    assertThat(started.string("$.data.items[2].expected")).isNull();
    assertThat(
            hq.get("/api/v1/stock-counts/" + count + "/review")
                .expect(200)
                .read("$.data.items[2].expected", Integer.class))
        .isEqualTo(50);
    String line = started.string("$.data.items[2].uid");

    // A negative count is refused; 46 counted means 4 short, 480 at cost.
    hq.put(
            "/api/v1/stock-counts/" + count + "/counts",
            "[{\"lineUid\":\"%s\",\"counted\":-1}]".formatted(line))
        .expect(422);
    Response recorded =
        hq.put(
                "/api/v1/stock-counts/" + count + "/counts",
                "[{\"lineUid\":\"%s\",\"counted\":46}]".formatted(line))
            .expect(200);
    assertThat(recorded.string("$.data.items[2].variance")).isNull();
    Response reviewed = hq.get("/api/v1/stock-counts/" + count + "/review").expect(200);
    assertThat(reviewed.read("$.data.items[2].variance", Integer.class)).isEqualTo(-4);
    // Saving counts keeps the sheet in the same order, and so does reopening it.
    assertThat(recorded.json().read("$.data.items[*].batchNumber", List.class)).isEqualTo(sheet);
    assertThat(
            hq.get("/api/v1/stock-counts/" + count)
                .expect(200)
                .json()
                .read("$.data.items[*].batchNumber", List.class))
        .isEqualTo(sheet);
    assertThat(reviewed.read("$.data.varianceValue", Double.class)).isEqualTo(-480.0);
    assertThat(reviewed.read("$.data.lossValue", Double.class)).isEqualTo(480.0);

    Response posted = hq.post("/api/v1/stock-counts/" + count + "/post", "{}").expect(200);
    assertThat(posted.string("$.data.status")).isEqualTo("POSTED");
    assertThat(
            hq.get("/api/v1/stock/" + amox + "/batches")
                .expect(200)
                .json()
                .read("$.data[?(@.batchNumber == 'AM-1')].quantity", List.class))
        .containsExactly(46);

    // The shortage reaches the books at cost: Dr 5100 stock losses 480 / Cr 1200 inventory 480.
    // FRD-11 (6 Dec 2026): the opening stock, 9,000 at cost, was booked Dr 1200 / Cr 3050 first.
    Api.eventually(() -> balance(admin, "5100") != 0);
    assertThat(balance(admin, "5100")).isEqualTo(480.0);
    assertThat(balance(admin, "3050")).isEqualTo(9000.0);
    assertThat(balance(admin, "1200")).isEqualTo(9000.0 - 480.0);

    // Posting twice, or recording on a posted count, is refused.
    assertThat(
            hq.post("/api/v1/stock-counts/" + count + "/post", "{}").expect(422).string("$.reason"))
        .isEqualTo("count_posted");
    assertThat(hq.get("/api/v1/stock-counts").expect(200).string("$.data.items[0].status"))
        .isEqualTo("POSTED");
  }

  @Test
  @DisplayName(
      "QA-STOCK-1: a count's gains are approved as its losses are, each against the limit on its"
          + " own, a controlled medicine always, and an approval names the gains it covers")
  void gains() {
    Api anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "SG" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    String email = code.toLowerCase() + "@test.local";
    String tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Gains %s","legalName":"Gains %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Neema Owner","email":"%s","password":"%s"}}
                """
                    .formatted(code, code, code, email, OWNER_PASSWORD))
            .expect(201)
            .string("$.data.uid");
    Api admin = anonymous.as(anonymous.signIn(email, OWNER_PASSWORD)).in(tenant, null);
    String branch =
        admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    String login =
        Staff.login(admin, anonymous, "Juma Manager", "BRANCH_MANAGER", MANAGER_PASSWORD).signIn();
    Api manager = anonymous.as(anonymous.signIn(login, MANAGER_PASSWORD)).in(tenant, branch);
    String amox = product(admin, "Amoxicillin 500mg", "OTC", 1_000);
    String zinc = product(admin, "Zinc 20mg", "OTC", 1_000);
    String morphine = product(admin, "Morphine 10mg", "CONTROLLED", 100);
    opening(manager, amox, "AMX-1", 100, 1_000);
    opening(manager, zinc, "ZN-1", 100, 1_000);
    opening(manager, morphine, "MOR-1", 20, 100);

    // One morphine found (100 at cost): a controlled medicine is always approved, gain or loss.
    Response first = manager.post("/api/v1/stock-counts", "{}").expect(201);
    counted(manager, first, "MOR-1", 21);
    Response controlled = post(manager, first, null).expect(403);
    assertThat(controlled.string("$.reason")).isEqualTo("approval_required");
    // Owner's decision of 6 Dec 2026: stock found of a controlled medicine is its own action.
    assertThat(controlled.string("$.action")).isEqualTo("CONTROLLED_ADJUSTMENT");
    assertThat(controlled.read("$.amount", Double.class)).isEqualTo(100.0);
    assertThat(controlled.string("$.reference"))
        .startsWith(first.string("$.data.number"))
        .contains("gains");
    post(manager, first, approveFor(manager, email, controlled)).expect(200);
    assertThat(onHand(manager, morphine)).isEqualTo(21);

    // 60 short (60,000) is approved for the count as before; recounted as 60 found instead, the
    // losses-only approval does not cover the gain, which needs its own (STOCK_WRITE_OFF).
    Response second = manager.post("/api/v1/stock-counts", "{}").expect(201);
    counted(manager, second, "AMX-1", 40);
    Response short60 = post(manager, second, null).expect(403);
    assertThat(short60.string("$.action")).isEqualTo("STOCK_WRITE_OFF");
    assertThat(short60.string("$.reference")).isEqualTo(second.string("$.data.number"));
    String lossesOnly = approveFor(manager, email, short60);
    counted(manager, second, "AMX-1", 160);
    assertThat(post(manager, second, lossesOnly).expect(403).string("$.reason"))
        .isEqualTo("approval_invalid");
    Response found60 = post(manager, second, null).expect(403);
    assertThat(found60.string("$.reason")).isEqualTo("approval_required");
    assertThat(found60.string("$.action")).isEqualTo("STOCK_WRITE_OFF");
    assertThat(found60.read("$.amount", Double.class)).isEqualTo(60_000.0);
    assertThat(found60.string("$.reference")).contains("gains");
    assertThat(onHand(manager, amox)).isEqualTo(100);
    post(manager, second, approveFor(manager, email, found60)).expect(200);
    assertThat(onHand(manager, amox)).isEqualTo(160);

    // 5 found (5,000) is below the limit: posted without a manager.
    Response third = manager.post("/api/v1/stock-counts", "{}").expect(201);
    counted(manager, third, "AMX-1", 165);
    post(manager, third, null).expect(200);
    assertThat(onHand(manager, amox)).isEqualTo(165);

    // 55 short of one and 55 found of another net to nothing, but each is above the limit.
    Response fourth = manager.post("/api/v1/stock-counts", "{}").expect(201);
    counted(manager, fourth, "AMX-1", 110);
    counted(manager, fourth, "ZN-1", 155);
    Response both = post(manager, fourth, null).expect(403);
    assertThat(both.string("$.action")).isEqualTo("STOCK_WRITE_OFF");
    assertThat(both.read("$.amount", Double.class)).isEqualTo(55_000.0);
    post(manager, fourth, approveFor(manager, email, both)).expect(200);
    assertThat(onHand(manager, amox)).isEqualTo(110);
    assertThat(onHand(manager, zinc)).isEqualTo(155);

    // Losses as before: 5 short goes through, 60 short is approved for the count's number.
    Response fifth = manager.post("/api/v1/stock-counts", "{}").expect(201);
    counted(manager, fifth, "AMX-1", 105);
    post(manager, fifth, null).expect(200);
    Response sixth = manager.post("/api/v1/stock-counts", "{}").expect(201);
    counted(manager, sixth, "AMX-1", 45);
    Response loss = post(manager, sixth, null).expect(403);
    assertThat(loss.string("$.action")).isEqualTo("STOCK_WRITE_OFF");
    assertThat(loss.read("$.amount", Double.class)).isEqualTo(60_000.0);
    assertThat(loss.string("$.reference")).isEqualTo(sixth.string("$.data.number"));
    post(manager, sixth, approveFor(manager, email, loss)).expect(200);
    assertThat(onHand(manager, amox)).isEqualTo(45);
  }

  private static String product(Api admin, String name, String schedule, int cost) {
    return admin
        .post(
            "/api/v1/products",
            """
            {"name":"%s","genericName":"%s","dosageForm":"TABLET","schedule":"%s",
             "sellingPrice":%d,"costPrice":%d}
            """
                .formatted(name, name, schedule, cost * 2, cost))
        .expect(201)
        .string("$.data.uid");
  }

  private static void opening(Api hq, String product, String batch, int quantity, int cost) {
    hq.post(
            "/api/v1/stock/opening",
            """
            {"productUid":"%s","batchNumber":"%s","expiryDate":"%s","quantity":%d,"unitCost":%d}
            """
                .formatted(product, batch, LocalDate.now().plusYears(1), quantity, cost))
        .expect(201);
  }

  private static void counted(Api hq, Response sheet, String batch, int counted) {
    List<String> uids = sheet.json().read("$.data.items[?(@.batchNumber == '" + batch + "')].uid");
    hq.put(
            "/api/v1/stock-counts/" + sheet.string("$.data.uid") + "/counts",
            "[{\"lineUid\":\"%s\",\"counted\":%d}]".formatted(uids.getFirst(), counted))
        .expect(200);
  }

  private static Response post(Api hq, Response sheet, String approval) {
    String path = "/api/v1/stock-counts/" + sheet.string("$.data.uid") + "/post";
    return approval == null ? hq.post(path, "{}") : hq.post(path, "{}", "X-Approval", approval);
  }

  /** The owner approves what the refusal names, on the requester's screen as the dialog does. */
  private static String approveFor(Api at, String owner, Response refused) {
    refused.expect(403);
    String amount = refused.optional("$.amount");
    String reference = refused.optional("$.reference");
    return at.post(
            "/api/v1/approvals",
            "{\"action\":\"%s\",\"amount\":%s,\"reference\":%s,\"login\":\"%s\",\"password\":\"%s\"}"
                .formatted(
                    refused.string("$.action"),
                    amount == null ? "null" : amount,
                    reference == null ? "null" : "\"" + reference + "\"",
                    owner,
                    OWNER_PASSWORD))
        .expect(201)
        .string("$.data.token");
  }

  private static int onHand(Api hq, String product) {
    List<Integer> quantities =
        hq.get("/api/v1/stock/" + product + "/batches")
            .expect(200)
            .json()
            .read("$.data[*].quantity");
    return quantities.stream().mapToInt(Integer::intValue).sum();
  }

  private static String product(Api admin, String name) {
    return admin
        .post(
            "/api/v1/products",
            """
            {"name":"%s","genericName":"%s","dosageForm":"TABLET","schedule":"OTC",
             "sellingPrice":300,"costPrice":100}
            """
                .formatted(name, name))
        .expect(201)
        .string("$.data.uid");
  }

  private static void opening(Api hq, String product, String batch, LocalDate expiry) {
    hq.post(
            "/api/v1/stock/opening",
            """
            {"productUid":"%s","batchNumber":"%s","expiryDate":"%s","quantity":10,"unitCost":100}
            """
                .formatted(product, batch, expiry))
        .expect(201);
  }

  private static double balance(Api admin, String code) {
    java.util.List<?> balances =
        admin
            .get("/api/v1/accounts")
            .expect(200)
            .json()
            .read("$.data[?(@.code == '" + code + "')].balance", java.util.List.class);
    return balances.isEmpty() ? 0 : ((Number) balances.get(0)).doubleValue();
  }
}
