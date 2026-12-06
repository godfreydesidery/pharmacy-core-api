package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
 * needs a branch the caller may work in, as a branch price does (QA-PRICE-2, api#123). Round 3: a
 * Normal price raised (product form, pricing grid, bulk update, product import) so far that a plan
 * or branch price already set ends up that deep needs the same approval (QA-PRICE-3, api#127).
 * Round 4: a Normal raise and a deep branch price sent at the same moment cannot both pass without
 * approval (QA-PRICE-5, api#135); rounding never turns a positive price into 0 (QA-PRICE-6,
 * api#136).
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
  private String managerLogin;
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
    managerLogin =
        Staff.login(admin, anonymous, "Juma Manager", "BRANCH_MANAGER", STAFF_PASSWORD, null)
            .signIn();
    manager = anonymous.as(anonymous.signIn(managerLogin, STAFF_PASSWORD)).in(tenantUid, kariakoo);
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
          + " (DEEP_PRICE); a shallow one does not; the till sells at the approved price")
  void deepPlanPrice() {
    String body =
        """
        {"name":"Rafiki","customerUid":"%s","customerName":"Rafiki","validFrom":"%s",
         "items":[{"productUid":"%s","minQuantity":1,"price":%d}]}
        """;
    Response refused =
        manager.post("/api/v1/price-lists", body.formatted(friend, LocalDate.now(), insulin, 1));
    assertThat(refused.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.action")).isEqualTo("DEEP_PRICE");
    // 99.998% below Normal, rounded up to the cent.
    assertThat(money(refused, "$.amount")).isEqualTo(100.0);
    // QA-PRICE-8: the reference names the plan, the medicine and the price, bound by a digest.
    assertThat(refused.string("$.reference")).startsWith("Rafiki: Insulin pen (");
    assertThat(refused.string("$.reference")).contains("): 1.00, 100.00% #");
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
    assertThat(cell.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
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

    // The reference names the plan and the file's deep price (QA-IMP-2); 99.84% below Normal is
    // covered by an approval of 100.
    String reference = check.string("$.data.approvals[0].reference");
    assertThat(reference).startsWith("Clinics: Insulin pen (" + sku + "): 100.00, 99.84% #");
    String token = approveFor(manager, "DEEP_PRICE", 100, reference);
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

    // The check and the import say which approval: DEEP_PRICE, 99.84% below Normal (60,000 to
    // 100, rounded up), the plan's name with the file's deep price and a digest of the file's deep
    // prices (QA-IMP-2), the branch the import is sent in; nobody else can approve for the owner
    // here, but a manager is not the owner, so no self-approval.
    String named = "Clinics: Insulin pen (" + sku + "): 100.00, 99.84% #";
    String reference = null;
    for (Response report :
        List.of(
            manager.upload(base + "/check", "prices.csv", deep).expect(200),
            manager.upload(base, "prices.csv", deep).expect(200))) {
      assertThat(report.read("$.data.saved", Boolean.class)).isFalse();
      assertThat(report.json().<List<String>>read("$.data.problems[*].reason"))
          .containsExactly("approval_required");
      assertThat(report.string("$.data.problems[0].approval.action")).isEqualTo("DEEP_PRICE");
      assertThat(report.json().<List<Object>>read("$.data.approvals")).hasSize(1);
      assertThat(report.string("$.data.approvals[0].action")).isEqualTo("DEEP_PRICE");
      assertThat(money(report, "$.data.approvals[0].amount")).isEqualTo(99.84);
      assertThat(report.string("$.data.approvals[0].reference")).startsWith(named);
      assertThat(report.json().<List<String>>read("$.data.approvals[0].items"))
          .containsExactly("Insulin pen (" + sku + "): 100.00, 99.84%");
      reference = reference == null ? report.string("$.data.approvals[0].reference") : reference;
      assertThat(report.string("$.data.approvals[0].reference")).isEqualTo(reference);
      assertThat(report.string("$.data.approvals[0].branchUid")).isEqualTo(kariakoo);
      assertThat(report.read("$.data.approvals[0].selfApproval", Boolean.class)).isFalse();
    }

    // Approvals that do not match the import are refused, and nothing is saved.
    String otherReference = approveFor(manager, "DEEP_PRICE", 100, "Wholesale");
    // The plan's name alone, as a single save of the plan is named, does not cover a file.
    String planOnly = approveFor(manager, "DEEP_PRICE", 100, "Clinics");
    String smaller = approveFor(manager, "DEEP_PRICE", 50, reference);
    String otherBranch = approveFor(manager.in(tenantUid, null), "DEEP_PRICE", 100, reference);
    for (String wrong : List.of(otherReference, planOnly, smaller, otherBranch)) {
      Response refused = manager.upload(base, "prices.csv", deep, "X-Approval", wrong).expect(200);
      assertThat(refused.read("$.data.saved", Boolean.class)).isFalse();
      assertThat(refused.json().<List<String>>read("$.data.problems[*].reason"))
          .containsExactly("approval_invalid");
      // It still names the approval to ask for.
      assertThat(refused.string("$.data.approvals[0].reference")).isEqualTo(reference);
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
    assertThat(refused.string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(refused, "$.amount")).isEqualTo(100.0);
    assertThat(refused.string("$.reference")).startsWith("Branch price at Kariakoo: Insulin pen (");
    assertThat(refused.string("$.reference")).endsWith("): 1.00, 100.00%");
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

    // The owner's decision of 6 Dec 2026 (#123): a promotion for every branch needs someone who
    // works at every branch.
    Response everywhere =
        arushaManager.post(
            "/api/v1/promotions", body.formatted("Everywhere", 5, insulin, "null", today()));
    assertThat(everywhere.expect(403).string("$.reason")).isEqualTo("all_branches_required");
    assertThat(everywhere.string("$.field")).isEqualTo("branchUid");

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

  // ------------------------------------------------------------------ QA-PRICE-3 Normal raised

  @Test
  @DisplayName(
      "QA-PRICE-3: Normal lowered to 1, a plan price of 1 and a branch price of 2, then Normal"
          + " raised back to 60,000: a manager must approve the raise (product form and pricing"
          + " grid); an approval for another price is refused; with the right one it saves")
  void normalRaisedAboveDeepPrices() {
    Api tenantWide = manager.in(tenantUid, null);
    String sku = admin.get("/api/v1/products/" + insulin).expect(200).string("$.data.sku");
    // 1. Lowering the Normal price by more than the maximum needs an approval now (#137).
    lowerToOne(tenantWide);
    // 2. Neither price is below Normal now, so neither asks.
    manager
        .post(
            "/api/v1/price-lists",
            """
            {"name":"SEED R4 two-step","active":true,"customerUid":"%s","validFrom":"%s",
             "items":[{"productUid":"%s","price":1,"minQuantity":1}]}
            """
                .formatted(friend, today(), insulin))
        .expect(201);
    manager
        .put(
            "/api/v1/branch-prices",
            "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":2}".formatted(insulin, kariakoo))
        .expect(200);

    // 3. Raised back: the plan price of 1 is 99.998% below 60,000 (rounded up: 100).
    String reference = "Insulin pen (" + sku + "): Normal Sale 60000.00";
    Response refused = editNormal(tenantWide, 60_000, null);
    assertThat(refused.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(refused, "$.amount")).isEqualTo(100.0);
    assertThat(refused.string("$.reference")).isEqualTo(reference);
    // The pricing grid's Normal cell asks the same.
    Response cell =
        tenantWide.put("/api/v1/pricing-plans/normal/prices/" + insulin, "{\"price\":60000}");
    assertThat(cell.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(money(cell, "$.amount")).isEqualTo(100.0);
    assertThat(cell.string("$.reference")).isEqualTo(reference);
    assertThat(
            admin
                .get("/api/v1/products/" + insulin)
                .expect(200)
                .read("$.data.sellingPrice", Double.class))
        .isEqualTo(1.0);

    // An approval for another Normal price does not cover this one.
    String other =
        approveFor(
            tenantWide, "DEEP_PRICE", 100, "Insulin pen (" + sku + "): Normal Sale 50000.00");
    assertThat(editNormal(tenantWide, 60_000, other).expect(403).string("$.reason"))
        .isEqualTo("approval_invalid");

    editNormal(tenantWide, 60_000, approveFor(tenantWide, refused)).expect(200);
    // The till sells at the prices the manager has now approved.
    Response quoted = quote(cashier);
    assertThat(quoted.read("$.data[0].unitPrice", Double.class)).isEqualTo(2.0);
    assertThat(quoted.string("$.data[0].source")).isEqualTo("BRANCH");
  }

  @Test
  @DisplayName(
      "QA-PRICE-3: a Normal change that leaves the plan and branch prices within the maximum, or"
          + " lowers Normal, needs no approval; past the maximum it does")
  void normalWithinMaximum() {
    Api tenantWide = manager.in(tenantUid, null);
    // 55,000 at Kariakoo (8.33% below 60,000) and 54,500 in a plan (9.17%): within 10%.
    manager
        .put(
            "/api/v1/branch-prices",
            "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":55000}"
                .formatted(insulin, kariakoo))
        .expect(200);
    String plan =
        manager
            .post(
                "/api/v1/price-lists",
                """
                {"name":"Clinics","customerType":"WHOLESALE",
                 "items":[{"productUid":"%s","minQuantity":1,"price":54500}]}
                """
                    .formatted(insulin))
            .expect(201)
            .string("$.data.uid");
    // 60,500: the plan price is 9.92% below. No approval; nor for lowering it, or a name change.
    editNormal(tenantWide, 60_500, null).expect(200);
    editNormal(tenantWide, 58_000, null).expect(200);
    editNormal(tenantWide, 58_000, null).expect(200);
    // 61,000: the plan price is 10.66% below it.
    Response refused = editNormal(tenantWide, 61_000, null);
    assertThat(refused.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(money(refused, "$.amount")).isEqualTo(10.66);
    // A switched-off plan prices nothing: off, the raise needs none.
    manager
        .put(
            "/api/v1/price-lists/" + plan,
            "{\"name\":\"Clinics\",\"customerType\":\"WHOLESALE\",\"active\":false}")
        .expect(200);
    editNormal(tenantWide, 61_000, null).expect(200);
  }

  @Test
  @DisplayName(
      "QA-PRICE-3: a bulk update of Normal prices that leaves plan or branch prices deep needs one"
          + " approval for the update, at the deepest, naming the deepest medicine and how many"
          + " more; a preview needs none")
  void bulkNormalRaise() {
    String syringe = product("Syringe", 1_000, 400);
    String insulinSku = admin.get("/api/v1/products/" + insulin).expect(200).string("$.data.sku");
    // Within 10% of today's Normal prices.
    manager
        .post(
            "/api/v1/price-lists",
            """
            {"name":"Clinics","customerType":"WHOLESALE",
             "items":[{"productUid":"%s","minQuantity":10,"price":54000}]}
            """
                .formatted(insulin))
        .expect(201);
    manager
        .put(
            "/api/v1/branch-prices",
            "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":950}".formatted(syringe, arusha))
        .expect(200);
    String body = "{\"percent\":50,\"roundTo\":0,\"rounding\":\"NEAREST\"}";
    manager.post("/api/v1/pricing-plans/normal/bulk/preview", body).expect(200);
    // +50%: the insulin's quantity price is 40% below 90,000, the syringe's 36.67% below 1,500.
    Response refused = manager.post("/api/v1/pricing-plans/normal/bulk", body);
    assertThat(refused.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(refused, "$.amount")).isEqualTo(40.0);
    // Bound to the update by a digest, and listing what it covers (QA-PRICE-8).
    assertThat(refused.string("$.reference"))
        .startsWith("Insulin pen (" + insulinSku + "): Normal Sale 90000.00 and 1 more #");
    assertThat(refused.read("$.itemCount", Integer.class)).isEqualTo(2);
    assertThat(
            admin
                .get("/api/v1/products/" + insulin)
                .expect(200)
                .read("$.data.sellingPrice", Double.class))
        .isEqualTo(60_000.0);
    manager
        .post("/api/v1/pricing-plans/normal/bulk", body, "X-Approval", approveFor(manager, refused))
        .expect(200);
    assertThat(
            admin
                .get("/api/v1/products/" + syringe)
                .expect(200)
                .read("$.data.sellingPrice", Double.class))
        .isEqualTo(1_500.0);
  }

  @Test
  @DisplayName(
      "QA-PRICE-3: a product import that raises Normal above a deep plan price needs one approval"
          + " for the file; the report names what to approve")
  void importNormalRaise() {
    Api tenantWide = manager.in(tenantUid, null);
    String sku = admin.get("/api/v1/products/" + insulin).expect(200).string("$.data.sku");
    lowerToOne(tenantWide);
    manager
        .post(
            "/api/v1/price-lists",
            """
            {"name":"Rafiki","customerUid":"%s","validFrom":"%s",
             "items":[{"productUid":"%s","minQuantity":1,"price":1}]}
            """
                .formatted(friend, today(), insulin))
        .expect(201);
    byte[] file =
        ("Code,Name,Cost,Price\n" + sku + ",Insulin pen,30000,60000\n")
            .getBytes(StandardCharsets.UTF_8);
    String reference = "Insulin pen (" + sku + "): Normal Sale 60000.00";

    Response check = tenantWide.upload("/api/v1/products/import/check", "products.csv", file);
    assertThat(check.expect(200).json().<List<String>>read("$.data.problems[*].reason"))
        .containsExactly("approval_required");
    Response refused = tenantWide.upload("/api/v1/products/import", "products.csv", file);
    assertThat(refused.expect(200).read("$.data.saved", Boolean.class)).isFalse();
    assertThat(refused.string("$.data.problems[0].reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.data.problems[0].approval.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(refused, "$.data.problems[0].approval.amount")).isEqualTo(100.0);
    // The deepest medicine's reference, bound to the file's changes by a digest (QA-IMP-2).
    String bound = refused.string("$.data.problems[0].approval.reference");
    assertThat(bound).startsWith(reference + " #");
    assertThat(refused.string("$.data.approvals[0].reference")).isEqualTo(bound);
    assertThat(refused.json().<List<String>>read("$.data.approvals[0].items"))
        .containsExactly(reference + ", 100.00%");
    assertThat(refused.read("$.data.approvals[0].itemCount", Integer.class)).isEqualTo(1);
    // The reference a single save of the medicine names does not cover the file.
    Response unbound =
        tenantWide.upload(
            "/api/v1/products/import",
            "products.csv",
            file,
            "X-Approval",
            approveFor(tenantWide, "DEEP_PRICE", 100, reference));
    assertThat(unbound.expect(200).read("$.data.saved", Boolean.class)).isFalse();
    assertThat(unbound.string("$.data.problems[0].reason")).isEqualTo("approval_invalid");
    assertThat(
            admin
                .get("/api/v1/products/" + insulin)
                .expect(200)
                .read("$.data.sellingPrice", Double.class))
        .isEqualTo(1.0);

    String token = approveFor(tenantWide, "DEEP_PRICE", 100, bound);
    Response saved =
        tenantWide.upload("/api/v1/products/import", "products.csv", file, "X-Approval", token);
    assertThat(saved.expect(200).read("$.data.saved", Boolean.class)).isTrue();
    assertThat(
            admin
                .get("/api/v1/products/" + insulin)
                .expect(200)
                .read("$.data.sellingPrice", Double.class))
        .isEqualTo(60_000.0);
  }

  // ------------------------------------------------------------------ QA-PRICE-5 race

  @Test
  @DisplayName(
      "QA-PRICE-5: a Normal raise to 60,000 and a branch price of 2 sent together, many times and"
          + " in both orders: never both saved without approval; the till never sells at 2 under"
          + " a Normal of 60,000")
  void raiseAndDeepBranchPriceTogether() throws Exception {
    Api tenantWide = manager.in(tenantUid, null);
    String branchPrice = "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":%s}";
    int rounds = 24;
    int raisesSaved = 0;
    int branchPricesSaved = 0;
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < rounds; round++) {
        // Normal 1 (approved, #137) and no branch price: each save alone passes.
        lowerToOne(tenantWide);
        manager
            .put("/api/v1/branch-prices", branchPrice.formatted(insulin, kariakoo, "null"))
            .expect(200);
        String raise = normalBody(60_000);
        // 0 to 6 ms apart; the raise leaves first in even rounds, the branch price in odd ones.
        long gap = (round / 2) % 4 * 2L;
        boolean raiseFirst = round % 2 == 0;
        CyclicBarrier start = new CyclicBarrier(2);
        Future<Response> raised =
            pool.submit(
                () -> {
                  start.await(10, TimeUnit.SECONDS);
                  if (!raiseFirst) {
                    Thread.sleep(gap);
                  }
                  return tenantWide.put("/api/v1/products/" + insulin, raise);
                });
        Future<Response> branched =
            pool.submit(
                () -> {
                  start.await(10, TimeUnit.SECONDS);
                  if (raiseFirst) {
                    Thread.sleep(gap);
                  }
                  return manager.put(
                      "/api/v1/branch-prices", branchPrice.formatted(insulin, kariakoo, 2));
                });
        Response r = raised.get(60, TimeUnit.SECONDS);
        Response b = branched.get(60, TimeUnit.SECONDS);
        String outcome = "round " + round + ": raise " + r.status() + ", branch " + b.status();
        assertThat(r.status()).as(outcome + " " + r.body()).isIn(200, 403);
        assertThat(b.status()).as(outcome + " " + b.body()).isIn(200, 403);
        assertThat(r.status() == 200 && b.status() == 200).as(outcome).isFalse();
        for (Response refused : List.of(r, b)) {
          if (refused.status() == 403) {
            assertThat(refused.string("$.reason")).as(outcome).isEqualTo("approval_required");
            assertThat(refused.string("$.action")).as(outcome).isEqualTo("DEEP_PRICE");
          }
        }
        raisesSaved += r.status() == 200 ? 1 : 0;
        branchPricesSaved += b.status() == 200 ? 1 : 0;
        // What the till charges agrees: the branch price of 2 only while Normal is still 1.
        Response quoted = quote(cashier);
        if ("BRANCH".equals(quoted.string("$.data[0].source"))) {
          assertThat(normalOf(insulin)).as(outcome).isEqualTo(1.0);
        }
      }
    } finally {
      pool.shutdownNow();
    }
    // Exactly one of each pair was saved.
    assertThat(raisesSaved + branchPricesSaved).isEqualTo(rounds);
  }

  // ------------------------------------------------------------------ QA-PRICE-6 rounding

  @Test
  @DisplayName(
      "QA-PRICE-6: bulk +10% with the default rounding (nearest 50) makes a 20 tablet 22, not 0;"
          + " the preview says so and gives the same lines; a rise never ends lower, a cut never"
          + " higher; a price of 0 stays 0; the till sells at 22")
  void bulkNeverRoundsToZero() {
    String singles =
        admin.post("/api/v1/categories", "{\"name\":\"Singles\"}").expect(201).string("$.data.uid");
    String tablet = productIn(singles, "Paracetamol single", 20, 10);
    String syrup = productIn(singles, "Cough syrup", 120, 60);
    // A medicine at 0 needs a manager (6 Dec 2026): the owner asks the branch manager.
    Response free = admin.post("/api/v1/products", productBody(singles, "Free sample", 0, 0));
    assertThat(free.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    String sample =
        admin
            .post(
                "/api/v1/products",
                productBody(singles, "Free sample", 0, 0),
                "X-Approval",
                approveAs(admin, free, managerLogin))
            .expect(201)
            .string("$.data.uid");

    // The issue's request: +10%, no roundTo (50, NEAREST).
    String rise = "{\"percent\":10,\"categoryUid\":\"%s\"}".formatted(singles);
    Response preview = manager.post("/api/v1/pricing-plans/normal/bulk/preview", rise).expect(200);
    assertThat(lineValue(preview, "Paracetamol single", "newPrice")).isEqualTo(22.0);
    assertThat(lineField(preview, "Paracetamol single", "note")).isEqualTo("NOT_ROUNDED_ZERO");
    // An ordinary price still rounds to the step: 132 -> 150.
    assertThat(lineValue(preview, "Cough syrup", "newPrice")).isEqualTo(150.0);
    assertThat(lineField(preview, "Cough syrup", "note")).isNull();
    // 0 stays 0: no line for it.
    assertThat(preview.json().<List<String>>read("$.data.lines[*].name"))
        .doesNotContain("Free sample");

    Response applied = manager.post("/api/v1/pricing-plans/normal/bulk", rise).expect(200);
    assertThat(applied.json().<Object>read("$.data.lines").toString())
        .isEqualTo(preview.json().<Object>read("$.data.lines").toString());
    assertThat(normalOf(tablet)).isEqualTo(22.0);
    assertThat(normalOf(syrup)).isEqualTo(150.0);
    assertThat(normalOf(sample)).isEqualTo(0.0);
    Response quoted =
        cashier
            .post(
                "/api/v1/pos/prices",
                "{\"lines\":[{\"productUid\":\"%s\",\"quantity\":10}]}".formatted(tablet))
            .expect(200);
    assertThat(quoted.read("$.data[0].unitPrice", Double.class)).isEqualTo(22.0);

    // A small cut rounded down: 22 - 10% = 19.80, not 0.
    Response cut =
        manager
            .post(
                "/api/v1/pricing-plans/normal/bulk/preview",
                "{\"percent\":-10,\"roundTo\":50,\"rounding\":\"DOWN\",\"categoryUid\":\"%s\"}"
                    .formatted(singles))
            .expect(200);
    assertThat(lineValue(cut, "Paracetamol single", "newPrice")).isEqualTo(19.8);
    // A small rise to the nearest 50 never lowers a price: 160 + 1% = 161.60, not 150; 22 + 1% =
    // 22.22, not 0; 150 + 1% rounds back to 150, which is no change (no line).
    productIn(singles, "Antacid", 160, 80);
    Response small =
        manager
            .post(
                "/api/v1/pricing-plans/normal/bulk/preview",
                "{\"percent\":1,\"categoryUid\":\"%s\"}".formatted(singles))
            .expect(200);
    assertThat(lineValue(small, "Paracetamol single", "newPrice")).isEqualTo(22.22);
    assertThat(lineValue(small, "Antacid", "newPrice")).isEqualTo(161.6);
    assertThat(lineField(small, "Antacid", "note")).isEqualTo("NOT_ROUNDED_REVERSED");
    assertThat(small.json().<List<String>>read("$.data.lines[*].name"))
        .doesNotContain("Cough syrup");
  }

  @Test
  @DisplayName(
      "QA-PRICE-6: a plan's bulk update at Normal - 90% (20 -> 2, nearest 50) and a plan rule of"
          + " -99.99% never give 0: 2.00 and 0.01")
  void planRoundingNeverZero() {
    String singles =
        admin.post("/api/v1/categories", "{\"name\":\"Singles\"}").expect(201).string("$.data.uid");
    String tablet = productIn(singles, "Paracetamol single", 20, 10);
    String body =
        "{\"name\":\"Staff\",\"customerType\":\"WHOLESALE\",\"adjustmentPercent\":-99.99}";
    Response refused = manager.post("/api/v1/price-lists", body);
    assertThat(refused.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    String plan =
        manager
            .post("/api/v1/price-lists", body, "X-Approval", approveFor(manager, refused))
            .expect(201)
            .string("$.data.uid");
    // The rule: 20 - 99.99% = 0.002, which is at least 0.01.
    Response rule = admin.get("/api/v1/products/" + tablet + "/plan-prices").expect(200);
    assertThat(planField(rule, plan, "basis")).isEqualTo("RULE");
    assertThat(number(planField(rule, plan, "price"))).isEqualTo(0.01);

    String cut = "{\"percent\":-90,\"categoryUid\":\"%s\"}".formatted(singles);
    Response preview =
        manager.post("/api/v1/pricing-plans/" + plan + "/bulk/preview", cut).expect(200);
    assertThat(lineValue(preview, "Paracetamol single", "newPrice")).isEqualTo(2.0);
    assertThat(lineField(preview, "Paracetamol single", "note")).isEqualTo("NOT_ROUNDED_ZERO");
    Response deep = manager.post("/api/v1/pricing-plans/" + plan + "/bulk", cut);
    assertThat(deep.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    manager
        .post(
            "/api/v1/pricing-plans/" + plan + "/bulk", cut, "X-Approval", approveFor(manager, deep))
        .expect(200);
    Response after = admin.get("/api/v1/products/" + tablet + "/plan-prices").expect(200);
    assertThat(planField(after, plan, "basis")).isEqualTo("PRICE");
    assertThat(number(planField(after, plan, "price"))).isEqualTo(2.0);
  }

  // ------------------------------------------------------------------ helpers

  private String productIn(String category, String name, int price, int cost) {
    return admin
        .post("/api/v1/products", productBody(category, name, price, cost))
        .expect(201)
        .string("$.data.uid");
  }

  private static String productBody(String category, String name, int price, int cost) {
    return """
        {"name":"%s","genericName":"%s","dosageForm":"TABLET","schedule":"OTC",
         "categoryUid":"%s","sellingPrice":%d,"costPrice":%d,"taxRatePercent":0}
        """
        .formatted(name, name, category, price, cost);
  }

  /** The insulin's Normal price lowered to 1, approved by the owner when it is a deep cut. */
  private void lowerToOne(Api at) {
    if (normalOf(insulin) == 1.0) {
      return;
    }
    Response refused = editNormal(at, 1, null);
    assertThat(refused.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    editNormal(at, 1, approveFor(at, refused)).expect(200);
  }

  /**
   * The manager {@code login} approves, on the screen of {@code at}, what {@code refused} asked.
   */
  private String approveAs(Api at, Response refused, String login) {
    return at.post(
            "/api/v1/approvals",
            "{\"action\":\"%s\",\"amount\":%s,\"reference\":%s,\"login\":\"%s\",\"password\":\"%s\"}"
                .formatted(
                    refused.string("$.action"),
                    money(refused, "$.amount"),
                    refused.optional("$.reference") == null
                        ? "null"
                        : "\"" + refused.string("$.reference") + "\"",
                    login,
                    STAFF_PASSWORD))
        .expect(201)
        .string("$.data.token");
  }

  private double normalOf(String product) {
    return admin
        .get("/api/v1/products/" + product)
        .expect(200)
        .read("$.data.sellingPrice", Double.class);
  }

  /** One field of the bulk line of the medicine called {@code name} (there is exactly one). */
  private static Object lineField(Response bulk, String name, String field) {
    List<Object> values = bulk.json().read("$.data.lines[?(@.name=='" + name + "')]." + field);
    assertThat(values).as(name + " in " + bulk.body()).hasSize(1);
    return values.get(0);
  }

  private static double lineValue(Response bulk, String name, String field) {
    return number(lineField(bulk, name, field));
  }

  /** One field of a plan's row in a medicine's plan prices. */
  private static Object planField(Response prices, String plan, String field) {
    List<Object> values = prices.json().read("$.data[?(@.planUid=='" + plan + "')]." + field);
    assertThat(values).as(plan + " in " + prices.body()).hasSize(1);
    return values.get(0);
  }

  private static double number(Object value) {
    return value instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(value));
  }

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

  /** The product form saved with the insulin's Normal price at {@code price}, as read. */
  private Response editNormal(Api at, int price, String approval) {
    String body = normalBody(price);
    return approval == null
        ? at.put("/api/v1/products/" + insulin, body)
        : at.put("/api/v1/products/" + insulin, body, "X-Approval", approval);
  }

  /** The product form's body with the insulin's Normal price at {@code price}, as read now. */
  private String normalBody(int price) {
    Response current = admin.get("/api/v1/products/" + insulin).expect(200);
    return """
        {"name":"%s","genericName":"%s","sku":"%s","dosageForm":"INJECTION","schedule":"OTC",
         "sellingPrice":%d,"costPrice":%s,"taxRatePercent":0,"active":true,"version":%d}
        """
        .formatted(
            current.string("$.data.name"),
            current.string("$.data.genericName"),
            current.string("$.data.sku"),
            price,
            current.read("$.data.costPrice", Double.class),
            current.read("$.data.version", Integer.class));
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
