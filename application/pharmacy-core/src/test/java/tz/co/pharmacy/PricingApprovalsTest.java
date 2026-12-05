package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;
import tz.co.pharmacy.support.Staff;

/**
 * Prices below Normal Sale wherever they are set (QA round 2 of 5 Dec 2026): a plan's price or
 * rule, an import, a bulk update and a branch price more than the pharmacy's maximum discount below
 * Normal need a manager, as a deep promotion does (QA-PRICE-1, api#122); a promotion for one branch
 * needs a branch the caller may work in, as a branch price does (QA-PRICE-2, api#123).
 */
class PricingApprovalsTest extends IntegrationTest {

  private static final String ADMIN_PASSWORD = "Admin#2026x-strong";
  private static final String STAFF_PASSWORD = "Pharm#2026x-strong";

  private Api anonymous;
  private Api admin;
  private Api manager;
  private Api cashier;
  private String tenantUid;
  private String adminEmail;
  private String kariakoo;
  private String arusha;
  private String insulin;
  private String friend;

  @BeforeEach
  void pharmacy() {
    anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "PA" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    adminEmail = code.toLowerCase() + "@test.local";
    tenantUid =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Prices %s","legalName":"Prices %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"KKO","name":"Kariakoo"},
                 "admin":{"name":"Neema Owner","email":"%s","password":"%s"}}
                """
                    .formatted(code, code, code, adminEmail, ADMIN_PASSWORD))
            .expect(201)
            .string("$.data.uid");
    admin = anonymous.as(anonymous.signIn(adminEmail, ADMIN_PASSWORD)).in(tenantUid, null);
    kariakoo =
        admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    arusha =
        admin
            .post("/api/v1/branches", "{\"code\":\"ARU\",\"name\":\"Arusha\"}")
            .expect(201)
            .string("$.data.uid");
    manager = staff("Juma Manager", "BRANCH_MANAGER", null).in(tenantUid, kariakoo);
    cashier = staff("Till", "CASHIER", null).in(tenantUid, kariakoo);
    insulin = product("Insulin pen", 60_000, 30_000);
    admin
        .in(tenantUid, kariakoo)
        .post(
            "/api/v1/stock/opening",
            """
            {"productUid":"%s","batchNumber":"INS-1","expiryDate":"%s","quantity":20,"unitCost":30000}
            """
                .formatted(insulin, LocalDate.now().plusYears(1)))
        .expect(201);
    friend =
        admin
            .post(
                "/api/v1/customers",
                "{\"name\":\"Rafiki\",\"phone\":\"+255700000041\",\"type\":\"RETAIL\"}")
            .expect(201)
            .string("$.data.uid");
  }

  // ------------------------------------------------------------------ QA-PRICE-1 plans

  @Test
  @DisplayName(
      "QA-PRICE-1: a plan's price deeper than the maximum discount needs a manager"
          + " (DEEP_PROMOTION); a shallow one does not; the till sells at the approved price")
  void deepPlanPrice() {
    String body =
        """
        {"name":"Rafiki","customerUid":"%s","customerName":"Rafiki","validFrom":"%s",
         "items":[{"productUid":"%s","minQuantity":1,"price":%d}]}
        """;
    Response refused =
        manager.post("/api/v1/price-lists", body.formatted(friend, LocalDate.now(), insulin, 1));
    assertThat(refused.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.action")).isEqualTo("DEEP_PROMOTION");
    // 99.998% below Normal, rounded up to the cent.
    assertThat(money(refused, "$.amount")).isEqualTo(100.0);
    assertThat(refused.string("$.reference")).isEqualTo("Rafiki");
    String plan =
        manager
            .post(
                "/api/v1/price-lists",
                body.formatted(friend, LocalDate.now(), insulin, 1),
                "X-Approval",
                approveFor(manager, refused))
            .expect(201)
            .string("$.data.uid");

    // Saved again with the same price: nothing is lowered, so nothing to approve.
    manager
        .put("/api/v1/price-lists/" + plan, body.formatted(friend, LocalDate.now(), insulin, 1))
        .expect(200);

    // The cashier sells three pens to the customer at the approved price.
    Response sale =
        cashier
            .post(
                "/api/v1/sales",
                """
                {"idempotencyKey":"%s","customerUid":"%s","lines":[{"productUid":"%s","quantity":3}],
                 "payments":[{"method":"CASH","amount":3}]}
                """
                    .formatted(UUID.randomUUID(), friend, insulin))
            .expect(201);
    assertThat(money(sale, "$.data.total")).isEqualTo(3.0);

    // Within the maximum (10%): no approval.
    String clinics =
        manager
            .post(
                "/api/v1/price-lists",
                """
                {"name":"Clinics","customerType":"WHOLESALE",
                 "items":[{"productUid":"%s","minQuantity":1,"price":54000}]}
                """
                    .formatted(insulin))
            .expect(201)
            .string("$.data.uid");
    // Lowered past it, by a save, one price, a bulk update or the plan's rule: approval needed.
    Response lowered =
        manager.put(
            "/api/v1/price-lists/" + clinics,
            """
            {"name":"Clinics","customerType":"WHOLESALE",
             "items":[{"productUid":"%s","minQuantity":1,"price":30000}]}
            """
                .formatted(insulin));
    assertThat(lowered.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(money(lowered, "$.amount")).isEqualTo(50.0);
    Response cell =
        manager.put(
            "/api/v1/pricing-plans/" + clinics + "/prices/" + insulin + "?minQuantity=10",
            "{\"price\":40000}");
    assertThat(cell.expect(403).string("$.action")).isEqualTo("DEEP_PROMOTION");
    Response bulk =
        manager.post(
            "/api/v1/pricing-plans/" + clinics + "/bulk",
            "{\"percent\":-50,\"roundTo\":0,\"rounding\":\"NEAREST\"}");
    assertThat(bulk.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(money(bulk, "$.amount")).isEqualTo(50.0);
    Response rule =
        manager.put(
            "/api/v1/price-lists/" + clinics,
            "{\"name\":\"Clinics\",\"customerType\":\"WHOLESALE\",\"adjustmentPercent\":-25}");
    assertThat(rule.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(money(rule, "$.amount")).isEqualTo(25.0);
    // A rule within the maximum, and a preview, need none.
    manager
        .put(
            "/api/v1/price-lists/" + clinics,
            "{\"name\":\"Clinics\",\"customerType\":\"WHOLESALE\",\"adjustmentPercent\":-10}")
        .expect(200);
    manager
        .post(
            "/api/v1/pricing-plans/" + clinics + "/bulk/preview",
            "{\"percent\":-50,\"roundTo\":0,\"rounding\":\"NEAREST\"}")
        .expect(200);
    assertThat(
            admin
                .get("/api/v1/price-lists/" + clinics)
                .expect(200)
                .read("$.data.items[0].price", Double.class))
        .isEqualTo(54_000.0);
  }

  @Test
  @DisplayName(
      "QA-PRICE-1: a switched-off plan is checked when it is switched on, and when it is given to"
          + " other customers")
  void switchedOnPlan() {
    String plan =
        manager
            .post(
                "/api/v1/price-lists",
                """
                {"name":"Later","customerType":"WHOLESALE","active":false,
                 "items":[{"productUid":"%s","minQuantity":1,"price":100}]}
                """
                    .formatted(insulin))
            .expect(201)
            .string("$.data.uid");
    // Switched on without naming its items (they are kept): its deep price is checked.
    String on = "{\"name\":\"Later\",\"customerType\":\"%s\",\"active\":true}";
    Response refused = manager.put("/api/v1/price-lists/" + plan, on.formatted("WHOLESALE"));
    assertThat(refused.expect(403).string("$.reason")).isEqualTo("approval_required");
    manager
        .put(
            "/api/v1/price-lists/" + plan,
            on.formatted("WHOLESALE"),
            "X-Approval",
            approveFor(manager, refused))
        .expect(200);
    // Approved for wholesale customers; given to retail ones, it asks again.
    Response moved = manager.put("/api/v1/price-lists/" + plan, on.formatted("RETAIL"));
    assertThat(moved.expect(403).string("$.reason")).isEqualTo("approval_required");
  }

  @Test
  @DisplayName(
      "QA-PRICE-1: an import that lowers a plan's prices past the maximum needs a manager once for"
          + " the file; prices it leaves as they are do not ask again")
  void deepImport() {
    String plan =
        manager
            .post(
                "/api/v1/price-lists",
                """
                {"name":"Clinics","customerType":"WHOLESALE",
                 "items":[{"productUid":"%s","minQuantity":1,"price":57000}]}
                """
                    .formatted(insulin))
            .expect(201)
            .string("$.data.uid");
    String sku = admin.get("/api/v1/products/" + insulin).expect(200).string("$.data.sku");
    String base = "/api/v1/price-lists/" + plan + "/import";
    byte[] deep =
        ("Code,Min quantity,Price\n" + sku + ",1,100\n" + sku + ",10,55000\n")
            .getBytes(StandardCharsets.UTF_8);

    Response check = manager.upload(base + "/check", "prices.csv", deep).expect(200);
    assertThat(check.json().<List<String>>read("$.data.problems[*].reason"))
        .containsExactly("approval_required");
    Response refused = manager.upload(base, "prices.csv", deep).expect(200);
    assertThat(refused.read("$.data.saved", Boolean.class)).isFalse();
    assertThat(refused.json().<List<String>>read("$.data.problems[*].reason"))
        .containsExactly("approval_required");
    assertThat(
            admin
                .get("/api/v1/price-lists/" + plan)
                .expect(200)
                .json()
                .<List<Object>>read("$.data.items"))
        .hasSize(1);

    // The plan's name is the reference; 99.84% below Normal is covered by an approval of 100.
    String token = approveFor(manager, "DEEP_PROMOTION", 100, "Clinics");
    Response saved = manager.upload(base, "prices.csv", deep, "X-Approval", token).expect(200);
    assertThat(saved.read("$.data.saved", Boolean.class)).isTrue();

    // The plan's own template imports back unchanged without an approval.
    byte[] template = manager.download(base + "/template");
    Response again = manager.upload(base, "prices.xlsx", template).expect(200);
    assertThat(again.read("$.data.saved", Boolean.class)).isTrue();
  }

  @Test
  @DisplayName(
      "QA-IMP-1: an import's report names the approval it needs (action, amount, reference,"
          + " branch); with exactly that approval it imports; another reference, a smaller amount"
          + " or another branch is refused and nothing is saved")
  void importNamesItsApproval() {
    String plan =
        manager
            .post(
                "/api/v1/price-lists",
                """
                {"name":"Clinics","customerType":"WHOLESALE",
                 "items":[{"productUid":"%s","minQuantity":1,"price":57000}]}
                """
                    .formatted(insulin))
            .expect(201)
            .string("$.data.uid");
    String sku = admin.get("/api/v1/products/" + insulin).expect(200).string("$.data.sku");
    String base = "/api/v1/price-lists/" + plan + "/import";
    byte[] deep = ("Code,Min quantity,Price\n" + sku + ",1,100\n").getBytes(StandardCharsets.UTF_8);

    // The check and the import say which approval: DEEP_PROMOTION, 99.84% below Normal (60,000 to
    // 100, rounded up), the plan's name, the branch the import is sent in; nobody else can approve
    // for the owner here, but a manager is not the owner, so no self-approval.
    for (Response report :
        List.of(
            manager.upload(base + "/check", "prices.csv", deep).expect(200),
            manager.upload(base, "prices.csv", deep).expect(200))) {
      assertThat(report.read("$.data.saved", Boolean.class)).isFalse();
      assertThat(report.json().<List<String>>read("$.data.problems[*].reason"))
          .containsExactly("approval_required");
      assertThat(report.string("$.data.problems[0].approval.action")).isEqualTo("DEEP_PROMOTION");
      assertThat(report.json().<List<Object>>read("$.data.approvals")).hasSize(1);
      assertThat(report.string("$.data.approvals[0].action")).isEqualTo("DEEP_PROMOTION");
      assertThat(money(report, "$.data.approvals[0].amount")).isEqualTo(99.84);
      assertThat(report.string("$.data.approvals[0].reference")).isEqualTo("Clinics");
      assertThat(report.string("$.data.approvals[0].branchUid")).isEqualTo(kariakoo);
      assertThat(report.read("$.data.approvals[0].selfApproval", Boolean.class)).isFalse();
    }

    // Approvals that do not match the import are refused, and nothing is saved.
    String otherReference = approveFor(manager, "DEEP_PROMOTION", 100, "Wholesale");
    String smaller = approveFor(manager, "DEEP_PROMOTION", 50, "Clinics");
    String otherBranch = approveFor(manager.in(tenantUid, null), "DEEP_PROMOTION", 100, "Clinics");
    for (String wrong : List.of(otherReference, smaller, otherBranch)) {
      Response refused = manager.upload(base, "prices.csv", deep, "X-Approval", wrong).expect(200);
      assertThat(refused.read("$.data.saved", Boolean.class)).isFalse();
      assertThat(refused.json().<List<String>>read("$.data.problems[*].reason"))
          .containsExactly("approval_invalid");
      // It still names the approval to ask for.
      assertThat(refused.string("$.data.approvals[0].reference")).isEqualTo("Clinics");
    }
    assertThat(
            admin
                .get("/api/v1/price-lists/" + plan)
                .expect(200)
                .read("$.data.items[0].price", Double.class))
        .isEqualTo(57000.0);

    // Exactly the approval the report named: imported, once.
    Response report = manager.upload(base + "/check", "prices.csv", deep).expect(200);
    String token =
        approveFor(
            manager,
            report.string("$.data.approvals[0].action"),
            money(report, "$.data.approvals[0].amount"),
            report.string("$.data.approvals[0].reference"));
    Response saved = manager.upload(base, "prices.csv", deep, "X-Approval", token).expect(200);
    assertThat(saved.read("$.data.saved", Boolean.class)).isTrue();
    assertThat(saved.json().<List<Object>>read("$.data.approvals")).isEmpty();
    assertThat(
            admin
                .get("/api/v1/price-lists/" + plan)
                .expect(200)
                .read("$.data.items[0].price", Double.class))
        .isEqualTo(100.0);
  }

  // ------------------------------------------------------------------ QA-PRICE-1 branch prices

  @Test
  @DisplayName(
      "QA-PRICE-1: a branch price deeper than the maximum needs a manager; a shallow one or a"
          + " raise does not; the till sells at the approved price")
  void deepBranchPrice() {
    String price = "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":%d}";
    Response refused = manager.put("/api/v1/branch-prices", price.formatted(insulin, kariakoo, 1));
    assertThat(refused.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.action")).isEqualTo("DEEP_PROMOTION");
    assertThat(money(refused, "$.amount")).isEqualTo(100.0);
    assertThat(refused.string("$.reference")).isEqualTo("Insulin pen");
    assertThat(quote(cashier).read("$.data[0].source", String.class)).isEqualTo("RETAIL");
    manager
        .put(
            "/api/v1/branch-prices",
            price.formatted(insulin, kariakoo, 1),
            "X-Approval",
            approveFor(manager, refused))
        .expect(200);
    Response quoted = quote(cashier);
    assertThat(quoted.read("$.data[0].unitPrice", Double.class)).isEqualTo(1.0);
    assertThat(quoted.string("$.data[0].source")).isEqualTo("BRANCH");

    // Raising it needs nothing; nor does a price within the maximum at another branch.
    manager.put("/api/v1/branch-prices", price.formatted(insulin, kariakoo, 2)).expect(200);
    manager.put("/api/v1/branch-prices", price.formatted(insulin, arusha, 55_000)).expect(200);
    // Lowered past it there: asked again.
    assertThat(
            manager
                .put("/api/v1/branch-prices", price.formatted(insulin, arusha, 50_000))
                .expect(403)
                .string("$.reason"))
        .isEqualTo("approval_required");
  }

  // ------------------------------------------------------------------ QA-PRICE-2 promotions

  @Test
  @DisplayName(
      "QA-PRICE-2: a manager of one branch cannot set or change another branch's promotion; their"
          + " own branch works; promotions still need a manager when deep")
  void promotionBranch() {
    Api arushaManager = staff("Arusha Manager", "BRANCH_MANAGER", arusha).in(tenantUid, arusha);
    String body =
        """
        {"name":"%s","percentOff":%d,"productUid":"%s","branchUid":%s,"validFrom":"%s"}
        """;
    Response elsewhere =
        arushaManager.post(
            "/api/v1/promotions",
            body.formatted("Kariakoo week", 5, insulin, q(kariakoo), today()));
    assertThat(elsewhere.expect(403).string("$.reason")).isEqualTo("branch_not_allowed");

    String own =
        arushaManager
            .post(
                "/api/v1/promotions", body.formatted("Arusha week", 5, insulin, q(arusha), today()))
            .expect(201)
            .string("$.data.uid");
    // Their own promotion cannot be moved to Kariakoo.
    assertThat(
            arushaManager
                .put(
                    "/api/v1/promotions/" + own,
                    body.formatted("Arusha week", 5, insulin, q(kariakoo), today()))
                .expect(403)
                .string("$.reason"))
        .isEqualTo("branch_not_allowed");

    // Kariakoo's own promotion: not theirs to change or switch off.
    String theirs =
        admin
            .post(
                "/api/v1/promotions",
                body.formatted("Kariakoo week", 5, insulin, q(kariakoo), today()))
            .expect(201)
            .string("$.data.uid");
    assertThat(
            arushaManager
                .put(
                    "/api/v1/promotions/" + theirs,
                    body.formatted("Kariakoo week", 5, insulin, q(arusha), today()))
                .expect(403)
                .string("$.reason"))
        .isEqualTo("branch_not_allowed");
    assertThat(arushaManager.delete("/api/v1/promotions/" + theirs).expect(403).string("$.reason"))
        .isEqualTo("branch_not_allowed");
    arushaManager.delete("/api/v1/promotions/" + own).expect(200);
    List<Boolean> active =
        admin
            .get("/api/v1/promotions")
            .expect(200)
            .json()
            .read("$.data[?(@.uid == '" + theirs + "')].active");
    assertThat(active).containsExactly(true);

    // Unchanged (owner decision pending): a promotion for every branch is catalogue.manage alone.
    arushaManager
        .post("/api/v1/promotions", body.formatted("Everywhere", 5, insulin, "null", today()))
        .expect(201);

    // Unchanged: a promotion deeper than the maximum needs a manager, in their own branch too.
    Response deep =
        arushaManager.post(
            "/api/v1/promotions", body.formatted("Arusha deal", 30, insulin, q(arusha), today()));
    assertThat(deep.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(deep.string("$.action")).isEqualTo("DEEP_PROMOTION");
    assertThat(money(deep, "$.amount")).isEqualTo(30.0);
    arushaManager
        .post(
            "/api/v1/promotions",
            body.formatted("Arusha deal", 30, insulin, q(arusha), today()),
            "X-Approval",
            approveFor(arushaManager, deep))
        .expect(201);
  }

  // ------------------------------------------------------------------ helpers

  /** A managed login with {@code role}, at one branch when {@code branch} is given. */
  private Api staff(String name, String role, String branch) {
    Staff.Login login = Staff.login(admin, anonymous, name, role, STAFF_PASSWORD, branch);
    return anonymous.as(anonymous.signIn(login.signIn(), STAFF_PASSWORD));
  }

  /** The owner approves, on the screen of {@code at}, the request {@code refused} asked for. */
  private String approveFor(Api at, Response refused) {
    return approveFor(
        at,
        refused.string("$.action"),
        money(refused, "$.amount"),
        refused.optional("$.reference"));
  }

  private String approveFor(Api at, String action, Number amount, String reference) {
    return at.post(
            "/api/v1/approvals",
            "{\"action\":\"%s\",\"amount\":%s,\"reference\":%s,\"login\":\"%s\",\"password\":\"%s\"}"
                .formatted(
                    action,
                    amount,
                    reference == null ? "null" : "\"" + reference + "\"",
                    adminEmail,
                    ADMIN_PASSWORD))
        .expect(201)
        .string("$.data.token");
  }

  private String product(String name, int price, int cost) {
    return admin
        .post(
            "/api/v1/products",
            """
            {"name":"%s","genericName":"%s","dosageForm":"INJECTION","schedule":"OTC",
             "sellingPrice":%d,"costPrice":%d,"taxRatePercent":0}
            """
                .formatted(name, name, price, cost))
        .expect(201)
        .string("$.data.uid");
  }

  /** The till's price of one insulin pen for a walk-in customer at the cashier's branch. */
  private Response quote(Api till) {
    return till.post(
            "/api/v1/pos/prices",
            "{\"lines\":[{\"productUid\":\"%s\",\"quantity\":1}]}".formatted(insulin))
        .expect(200);
  }

  private static String q(String uid) {
    return "\"" + uid + "\"";
  }

  private static LocalDate today() {
    return LocalDate.now();
  }

  private static double money(Response response, String path) {
    Object value = response.json().read(path);
    return value instanceof Number number
        ? number.doubleValue()
        : Double.parseDouble((String) value);
  }
}
