package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;
import tz.co.pharmacy.support.Staff;

/**
 * The owner's pricing and approval decisions of 6 Dec 2026: deep prices are DEEP_PRICE (promotions
 * keep DEEP_PROMOTION); a single deep plan or branch price is approved for exactly that medicine
 * and price (QA-PRICE-8, api#141); discounts stack, and a till line taken past the maximum by two
 * or more of them needs a manager (api#130); tenant-wide pricing is saved and approved only by
 * people who work at every branch (api#123, api#131); a price of 0 always needs a manager, a price
 * below cost is saved with a warning; a Normal cut past the maximum needs a manager, and a cost-0
 * batch's write-off value no longer follows a Normal price lowered on the spot (api#137); plans out
 * of their dates are left out of the checks; a price save that waits too long on another says
 * prices_busy (api#142).
 */
class PricingDecisionsTest extends IntegrationTest {

  private static final String ADMIN_PASSWORD = "Admin#2026x-strong";
  private static final String STAFF_PASSWORD = "Pharm#2026x-strong";

  @Autowired DataSource dataSource;

  private Api anonymous;
  private Api admin;
  private Api manager;
  private Api tenantWide;
  private Api cashier;
  private Api arushaManager;
  private String arushaLogin;
  private String managerLogin;
  private String tenantUid;
  private String adminEmail;
  private String kariakoo;
  private String arusha;
  private String insulin;
  private String insulinSku;

  @BeforeEach
  void pharmacy() {
    anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "PD" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    adminEmail = code.toLowerCase() + "@test.local";
    tenantUid =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Decisions %s","legalName":"Decisions %s Ltd","country":"TZ",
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
        Staff.login(admin, anonymous, "Juma Manager", "BRANCH_MANAGER", STAFF_PASSWORD).signIn();
    Api managerSession = anonymous.as(anonymous.signIn(managerLogin, STAFF_PASSWORD));
    manager = managerSession.in(tenantUid, kariakoo);
    tenantWide = managerSession.in(tenantUid, null);
    arushaLogin =
        Staff.login(admin, anonymous, "Arusha Manager", "BRANCH_MANAGER", STAFF_PASSWORD, arusha)
            .signIn();
    arushaManager =
        anonymous.as(anonymous.signIn(arushaLogin, STAFF_PASSWORD)).in(tenantUid, arusha);
    Staff.Login till = Staff.login(admin, anonymous, "Till", "CASHIER", STAFF_PASSWORD);
    cashier = anonymous.as(anonymous.signIn(till.signIn(), STAFF_PASSWORD)).in(tenantUid, kariakoo);
    insulin = product("Insulin pen", 60_000, 30_000);
    insulinSku = sku(insulin);
    admin
        .in(tenantUid, kariakoo)
        .post(
            "/api/v1/stock/opening",
            """
            {"productUid":"%s","batchNumber":"INS-1","expiryDate":"%s","quantity":20,"unitCost":30000}
            """
                .formatted(insulin, LocalDate.now().plusYears(1)))
        .expect(201);
  }

  // ------------------------------------------------------------------ QA-PRICE-8 (api#141)

  @Test
  @DisplayName(
      "QA-PRICE-8: a deep grid cell is approved naming the medicine and the price; an approval for"
          + " ORS does not cover the insulin pen; a list save names every deep price; a branch"
          + " price names its branch")
  void singleSavesNameTheMedicine() {
    String ors = product("ORS sachet", 500, 200);
    String orsSku = sku(ors);
    String plan =
        manager
            .post("/api/v1/price-lists", "{\"name\":\"Clinics\",\"customerType\":\"WHOLESALE\"}")
            .expect(201)
            .string("$.data.uid");

    Response orsCell =
        manager.put("/api/v1/pricing-plans/" + plan + "/prices/" + ors, "{\"price\":200}");
    assertThat(orsCell.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(orsCell.string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(orsCell, "$.amount")).isEqualTo(60.0);
    assertThat(orsCell.string("$.reference"))
        .isEqualTo("Clinics: ORS sachet (" + orsSku + "): 200.00, 60.00%");
    String orsToken = approveFor(manager, orsCell);

    // The ORS approval, sent for the insulin pen at 50% off: refused, the pen is not priced.
    Response pen =
        manager.put(
            "/api/v1/pricing-plans/" + plan + "/prices/" + insulin,
            "{\"price\":30000}",
            "X-Approval",
            orsToken);
    assertThat(pen.expect(403).string("$.reason")).isEqualTo("approval_invalid");
    assertThat(pen.string("$.reference"))
        .isEqualTo("Clinics: Insulin pen (" + insulinSku + "): 30000.00, 50.00%");
    manager
        .put(
            "/api/v1/pricing-plans/" + plan + "/prices/" + ors,
            "{\"price\":200}",
            "X-Approval",
            orsToken)
        .expect(200);

    // A list saved by hand with two deep prices: one approval naming both, bound by a digest.
    String body =
        """
        {"name":"Clinics","customerType":"WHOLESALE",
         "items":[{"productUid":"%s","minQuantity":1,"price":100},
                  {"productUid":"%s","minQuantity":1,"price":30000}]}
        """
            .formatted(ors, insulin);
    Response list = manager.put("/api/v1/price-lists/" + plan, body);
    assertThat(list.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(list, "$.amount")).isEqualTo(80.0);
    assertThat(list.string("$.reference"))
        .startsWith("Clinics: ORS sachet (" + orsSku + "): 100.00, 80.00% and 1 more #");
    assertThat(list.json().<List<String>>read("$.items"))
        .containsExactly(
            "ORS sachet (" + orsSku + "): 100.00, 80.00%",
            "Insulin pen (" + insulinSku + "): 30000.00, 50.00%");
    assertThat(list.read("$.itemCount", Integer.class)).isEqualTo(2);
    manager
        .put("/api/v1/price-lists/" + plan, body, "X-Approval", approveFor(manager, list))
        .expect(200);

    // A branch price names the branch, the medicine and the price.
    Response branch =
        manager.put(
            "/api/v1/branch-prices",
            "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":30000}"
                .formatted(insulin, kariakoo));
    assertThat(branch.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(branch.string("$.reference"))
        .isEqualTo("Branch price at Kariakoo: Insulin pen (" + insulinSku + "): 30000.00, 50.00%");
  }

  // ------------------------------------------------------------------ api#130 stacking

  @Test
  @DisplayName(
      "api#130: a branch price of 10% and a promotion of 10% stack to 19% at the till, and a till"
          + " discount of 10% on top to 27.1%: each sale line past the maximum needs a manager"
          + " (DEEP_DISCOUNT) naming the medicine; with the approval it sells at 43,740")
  void stackedDiscountsAtTheTill() {
    // Stock first: opening stock after the branch has sold needs its own approval.
    String ors = product("ORS sachet", 1_000, 400, kariakoo);
    String plaster = product("Plaster", 1_000, 400, kariakoo);
    manager
        .put(
            "/api/v1/branch-prices",
            "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":54000}"
                .formatted(insulin, kariakoo))
        .expect(200);
    manager
        .post(
            "/api/v1/promotions",
            """
            {"name":"Pen week","percentOff":10,"productUid":"%s","branchUid":"%s","validFrom":"%s"}
            """
                .formatted(insulin, kariakoo, LocalDate.now()))
        .expect(201);
    Response quoted =
        cashier
            .post(
                "/api/v1/pos/prices",
                "{\"lines\":[{\"productUid\":\"%s\",\"quantity\":1}]}".formatted(insulin))
            .expect(200);
    assertThat(quoted.read("$.data[0].unitPrice", Double.class)).isEqualTo(48_600.0);
    assertThat(quoted.read("$.data[0].discountLayers", Integer.class)).isEqualTo(2);

    // Branch price and promotion: 19% below Normal, two layers, past the 10% maximum.
    String key = UUID.randomUUID().toString();
    String sale = sale(key, 0);
    Response refused = cashier.post("/api/v1/sales", sale);
    assertThat(refused.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.action")).isEqualTo("DEEP_DISCOUNT");
    assertThat(money(refused, "$.amount")).isEqualTo(19.0);
    assertThat(refused.string("$.reference"))
        .isEqualTo("Sale " + key + ": Insulin pen: 48600.00 (Normal 60000.00), 19.00%");
    Response sold =
        cashier.post("/api/v1/sales", sale, "X-Approval", approveFor(cashier, refused)).expect(201);
    assertThat(money(sold, "$.data.total")).isEqualTo(48_600.0);

    // And a till discount of 10% on top: 27.1%.
    String key2 = UUID.randomUUID().toString();
    String discounted = sale(key2, 10);
    Response deeper = manager.post("/api/v1/sales", discounted);
    assertThat(deeper.expect(403).string("$.action")).isEqualTo("DEEP_DISCOUNT");
    assertThat(money(deeper, "$.amount")).isEqualTo(27.1);
    assertThat(deeper.string("$.reference"))
        .isEqualTo("Sale " + key2 + ": Insulin pen: 43740.00 (Normal 60000.00), 27.10%");
    assertThat(deeper.json().<List<String>>read("$.items"))
        .containsExactly("Insulin pen: 43740.00 (Normal 60000.00), 27.10%");
    // An approval for the first sale does not cover this one.
    assertThat(
            manager
                .post(
                    "/api/v1/sales",
                    discounted,
                    "X-Approval",
                    approveFor(manager, "DEEP_DISCOUNT", 30, "Sale " + key2))
                .expect(403)
                .string("$.reason"))
        .isEqualTo("approval_invalid");
    Response sold2 =
        manager
            .post("/api/v1/sales", discounted, "X-Approval", approveFor(manager, deeper))
            .expect(201);
    assertThat(money(sold2, "$.data.total")).isEqualTo(43_740.0);

    // One layer alone within the maximum, with a till discount within it: 5% + 5% = 9.75%.
    manager
        .put(
            "/api/v1/branch-prices",
            "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":950}".formatted(ors, kariakoo))
        .expect(200);
    manager.post("/api/v1/sales", saleOf(UUID.randomUUID().toString(), ors, 5, 950)).expect(201);
    // The till discount alone past the maximum keeps its own approval, named by the sale.
    String key3 = UUID.randomUUID().toString();
    Response alone = manager.post("/api/v1/sales", saleOf(key3, plaster, 15, 1_000));
    assertThat(alone.expect(403).string("$.action")).isEqualTo("DEEP_DISCOUNT");
    assertThat(money(alone, "$.amount")).isEqualTo(15.0);
    assertThat(alone.string("$.reference")).isEqualTo("Sale " + key3);
  }

  // ------------------------------------------------------------------ api#123, api#131

  @Test
  @DisplayName(
      "api#123/#131: a manager of one branch may not save tenant-wide pricing"
          + " (all_branches_required, with the field), nor approve a tenant-wide price asked with"
          + " no branch; their own branch's prices and other approvals are unchanged")
  void tenantWidePricingNeedsEveryBranch() {
    String promotion =
        """
        {"name":"%s","percentOff":5,"productUid":"%s","branchUid":%s,"validFrom":"%s"}
        """;
    Response everywhere =
        arushaManager.post(
            "/api/v1/promotions",
            promotion.formatted("Everywhere", insulin, "null", LocalDate.now()));
    assertThat(everywhere.expect(403).string("$.reason")).isEqualTo("all_branches_required");
    assertThat(everywhere.string("$.field")).isEqualTo("branchUid");
    String shared =
        admin
            .post(
                "/api/v1/promotions",
                promotion.formatted("Everywhere", insulin, "null", LocalDate.now()))
            .expect(201)
            .string("$.data.uid");
    // Not theirs to move to their own branch, change or switch off.
    assertThat(
            arushaManager
                .put(
                    "/api/v1/promotions/" + shared,
                    promotion.formatted("Everywhere", insulin, q(arusha), LocalDate.now()))
                .expect(403)
                .string("$.reason"))
        .isEqualTo("all_branches_required");
    assertThat(arushaManager.delete("/api/v1/promotions/" + shared).expect(403).string("$.reason"))
        .isEqualTo("all_branches_required");
    // Their own branch's promotion and branch price still work.
    arushaManager
        .post(
            "/api/v1/promotions",
            promotion.formatted("Arusha week", insulin, q(arusha), LocalDate.now()))
        .expect(201);
    arushaManager
        .put(
            "/api/v1/branch-prices",
            "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":57000}"
                .formatted(insulin, arusha))
        .expect(200);

    // Price lists, the pricing grid, bulk updates and the Normal price apply at every branch.
    assertThat(
            arushaManager
                .post("/api/v1/price-lists", "{\"name\":\"Arusha\",\"customerType\":\"WHOLESALE\"}")
                .expect(403)
                .string("$.reason"))
        .isEqualTo("all_branches_required");
    Response cell =
        arushaManager.put("/api/v1/pricing-plans/normal/prices/" + insulin, "{\"price\":61000}");
    assertThat(cell.expect(403).string("$.reason")).isEqualTo("all_branches_required");
    assertThat(cell.string("$.field")).isEqualTo("plan");
    assertThat(
            arushaManager
                .post("/api/v1/pricing-plans/normal/bulk", "{\"percent\":5}")
                .expect(403)
                .string("$.reason"))
        .isEqualTo("all_branches_required");
    arushaManager.post("/api/v1/pricing-plans/normal/bulk/preview", "{\"percent\":5}").expect(200);
    Response form = arushaManager.put("/api/v1/products/" + insulin, productBody(insulin, 61_000));
    assertThat(form.expect(403).string("$.reason")).isEqualTo("all_branches_required");
    assertThat(form.string("$.field")).isEqualTo("sellingPrice");
    // The same product form without a price change still saves.
    arushaManager.put("/api/v1/products/" + insulin, productBody(insulin, 60_000)).expect(200);

    // A pricing setting, by someone who may change settings but works at one branch only.
    admin
        .post(
            "/api/v1/roles",
            "{\"code\":\"BRANCH_SETTINGS\",\"name\":\"Branch settings\","
                + "\"permissions\":[\"settings.manage\"]}")
        .expect(201);
    String settingsLogin =
        Staff.login(admin, anonymous, "Settings", "BRANCH_SETTINGS", STAFF_PASSWORD, arusha)
            .signIn();
    Api settings =
        anonymous.as(anonymous.signIn(settingsLogin, STAFF_PASSWORD)).in(tenantUid, arusha);
    Response setting = settings.put("/api/v1/settings", "{\"maxDiscountPercent\":40}");
    assertThat(setting.expect(403).string("$.reason")).isEqualTo("all_branches_required");
    assertThat(setting.string("$.field")).isEqualTo("maxDiscountPercent");
    // Sent back unchanged, it asks nothing.
    settings
        .put("/api/v1/settings", "{\"maxDiscountPercent\":10,\"expiryAlertDays\":45}")
        .expect(200);

    // A tenant-wide deep price list, asked with no branch: the Arusha manager may not approve it.
    String deepList =
        """
        {"name":"Wholesale","customerType":"WHOLESALE",
         "items":[{"productUid":"%s","minQuantity":1,"price":36000}]}
        """
            .formatted(insulin);
    Response refused = tenantWide.post("/api/v1/price-lists", deepList);
    assertThat(refused.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    Response notArusha =
        tenantWide.post(
            "/api/v1/approvals",
            approval(
                "DEEP_PRICE",
                money(refused, "$.amount"),
                refused.string("$.reference"),
                arushaLogin,
                STAFF_PASSWORD));
    assertThat(notArusha.expect(403).string("$.reason")).isEqualTo("all_branches_required");
    assertThat(notArusha.string("$.field")).isEqualTo("login");
    tenantWide
        .post("/api/v1/price-lists", deepList, "X-Approval", approveFor(tenantWide, refused))
        .expect(201);
    // Other actions keep their rule: the Arusha manager approves a no-branch class change.
    tenantWide
        .post(
            "/api/v1/approvals",
            approval("SCHEDULE_CHANGE", 0, "Any product", arushaLogin, STAFF_PASSWORD))
        .expect(201);
  }

  @Test
  @DisplayName(
      "QA-APPR-3 (api#149): a tenant-wide deep price asked with a branch header is not approved by"
          + " a manager of that branch alone (all_branches_required at the save, approval unspent);"
          + " a branch price there still is")
  void tenantWidePriceWithABranchHeaderNeedsEveryBranch() {
    Api atArusha =
        anonymous.as(anonymous.signIn(managerLogin, STAFF_PASSWORD)).in(tenantUid, arusha);

    // A pricing-plan cell (every branch), asked at Arusha.
    String plan =
        admin
            .post("/api/v1/price-lists", "{\"name\":\"Clinics\",\"customerType\":\"WHOLESALE\"}")
            .expect(201)
            .string("$.data.uid");
    String cell = "/api/v1/pricing-plans/" + plan + "/prices/" + insulin;
    Response asked = atArusha.put(cell, "{\"price\":30000}");
    assertThat(asked.expect(403).string("$.reason")).isEqualTo("approval_required");
    String arushaToken = approveAs(atArusha, asked, arushaLogin);
    Response refused = atArusha.put(cell, "{\"price\":30000}", "X-Approval", arushaToken);
    assertThat(refused.expect(403).string("$.reason")).isEqualTo("all_branches_required");
    assertThat(refused.string("$.action")).isEqualTo("DEEP_PRICE");
    // The owner's approval (every branch) saves it.
    atArusha.put(cell, "{\"price\":30000}", "X-Approval", approveFor(atArusha, asked)).expect(200);

    // A Normal Sale cut, asked at Arusha.
    String ors = product("ORS sachet", 500, 200);
    String normal = "/api/v1/pricing-plans/normal/prices/" + ors;
    Response cut = atArusha.put(normal, "{\"price\":300}");
    assertThat(cut.expect(403).string("$.reason")).isEqualTo("approval_required");
    Response cutRefused =
        atArusha.put(
            normal, "{\"price\":300}", "X-Approval", approveAs(atArusha, cut, arushaLogin));
    assertThat(cutRefused.expect(403).string("$.reason")).isEqualTo("all_branches_required");
    assertThat(normalOf(ors)).isEqualTo(500.0);

    // A branch price at Arusha keeps its branch's approvers: the Arusha manager approves it.
    String branchPrice =
        "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":30000}".formatted(insulin, arusha);
    Response deepThere = atArusha.put("/api/v1/branch-prices", branchPrice);
    assertThat(deepThere.expect(403).string("$.reason")).isEqualTo("approval_required");
    atArusha
        .put(
            "/api/v1/branch-prices",
            branchPrice,
            "X-Approval",
            approveAs(atArusha, deepThere, arushaLogin))
        .expect(200);
  }

  // ------------------------------------------------------------------ price 0 and below cost

  @Test
  @DisplayName(
      "a price of 0 anywhere needs a manager (DEEP_PRICE, 100%) naming the medicine; a 100%"
          + " promotion keeps DEEP_PROMOTION; a price below cost saves with a below_cost warning")
  void zeroPricesAndBelowCost() {
    String body =
        """
        {"name":"Free sample","genericName":"Free sample","dosageForm":"TABLET","schedule":"OTC",
         "sku":"FREE-1","sellingPrice":0,"costPrice":0,"taxRatePercent":0}
        """;
    Response created = admin.post("/api/v1/products", body);
    assertThat(created.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(created, "$.amount")).isEqualTo(100.0);
    assertThat(created.string("$.reference")).isEqualTo("Free sample (FREE-1): Normal Sale 0.00");
    admin
        .post("/api/v1/products", body, "X-Approval", approveAs(admin, created, managerLogin))
        .expect(201);

    Response normal =
        tenantWide.put("/api/v1/pricing-plans/normal/prices/" + insulin, "{\"price\":0}");
    assertThat(normal.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(normal, "$.amount")).isEqualTo(100.0);
    assertThat(normal.string("$.reference"))
        .isEqualTo("Insulin pen (" + insulinSku + "): Normal Sale 0.00");
    String plan =
        manager
            .post("/api/v1/price-lists", "{\"name\":\"Staff\",\"customerType\":\"WHOLESALE\"}")
            .expect(201)
            .string("$.data.uid");
    Response cell =
        manager.put("/api/v1/pricing-plans/" + plan + "/prices/" + insulin, "{\"price\":0}");
    assertThat(cell.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(cell.string("$.reference"))
        .isEqualTo("Staff: Insulin pen (" + insulinSku + "): 0.00, 100.00%");
    Response branch =
        manager.put(
            "/api/v1/branch-prices",
            "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":0}"
                .formatted(insulin, kariakoo));
    assertThat(money(branch.expect(403), "$.amount")).isEqualTo(100.0);
    Response list =
        manager.put(
            "/api/v1/price-lists/" + plan,
            """
            {"name":"Staff","customerType":"WHOLESALE",
             "items":[{"productUid":"%s","minQuantity":1,"price":0}]}
            """
                .formatted(insulin));
    assertThat(list.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(list, "$.amount")).isEqualTo(100.0);
    // An import of a new medicine at 0 names the approval too.
    Response imported =
        tenantWide.upload(
            "/api/v1/products/import",
            "products.csv",
            ("Code,Name,Type,Generic name,Dosage form,Cost,Price\n"
                    + "FREE-2,Gift tablet,MEDICINE,Gift,TABLET,0,0\n")
                .getBytes(StandardCharsets.UTF_8));
    assertThat(imported.expect(200).read("$.data.saved", Boolean.class)).isFalse();
    assertThat(imported.json().<List<String>>read("$.data.problems[*].reason"))
        .as(imported.body())
        .containsExactly("approval_required");
    assertThat(imported.string("$.data.approvals[0].action")).isEqualTo("DEEP_PRICE");
    assertThat(money(imported, "$.data.approvals[0].amount")).isEqualTo(100.0);
    assertThat(imported.string("$.data.approvals[0].reference"))
        .startsWith("Gift tablet (FREE-2): Normal Sale 0.00 #");
    // A 100% promotion keeps its rule.
    Response promotion =
        manager.post(
            "/api/v1/promotions",
            "{\"name\":\"Free week\",\"percentOff\":100,\"productUid\":\"%s\",\"validFrom\":\"%s\"}"
                .formatted(insulin, LocalDate.now()));
    assertThat(promotion.expect(403).string("$.action")).isEqualTo("DEEP_PROMOTION");

    // Below cost: saved, with a warning naming the medicine, the price and the cost.
    String syrup = product("Cough syrup", 1_000, 950);
    String syrupSku = sku(syrup);
    Response cut =
        tenantWide
            .put("/api/v1/pricing-plans/normal/prices/" + syrup, "{\"price\":940}")
            .expect(200);
    assertThat(cut.string("$.warnings[0].reason")).isEqualTo("below_cost");
    assertThat(cut.string("$.warnings[0].field")).isEqualTo("price");
    assertThat(cut.read("$.warnings[0].price", Double.class)).isEqualTo(940.0);
    assertThat(cut.read("$.warnings[0].cost", Double.class)).isEqualTo(950.0);
    assertThat(cut.string("$.warnings[0].productUid")).isEqualTo(syrup);
    assertThat(cut.json().<Object>read("$.warnings[0].plan")).isNull();
    assertThat(cut.string("$.warnings[0].message"))
        .isEqualTo(
            "Cough syrup ("
                + syrupSku
                + ") is priced below its cost in Normal Sale: 940.00 against a cost of 950.00.");
    Response form =
        tenantWide.put("/api/v1/products/" + syrup, productBody(syrup, 930)).expect(200);
    assertThat(form.string("$.warnings[0].field")).isEqualTo("sellingPrice");
    Response planCell =
        manager
            .put("/api/v1/pricing-plans/" + plan + "/prices/" + syrup, "{\"price\":900}")
            .expect(200);
    assertThat(planCell.string("$.warnings[0].plan")).isEqualTo("Staff");
    Response branchPrice =
        manager
            .put(
                "/api/v1/branch-prices",
                "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":920}"
                    .formatted(syrup, kariakoo))
            .expect(200);
    assertThat(branchPrice.string("$.warnings[0].message")).contains("Normal Sale at Kariakoo");
    // At or above cost, or unchanged: no warnings member.
    Response same =
        tenantWide
            .put("/api/v1/pricing-plans/normal/prices/" + syrup, "{\"price\":930}")
            .expect(200);
    assertThat(same.optional("$.warnings")).isNull();
  }

  // ------------------------------------------------------------------ api#137

  @Test
  @DisplayName(
      "api#137: a Normal cut of more than the maximum in one save needs a manager (product form,"
          + " grid, bulk, import); a small cut does not")
  void normalCutsPastTheMaximum() {
    Response cut = tenantWide.put("/api/v1/products/" + insulin, productBody(insulin, 51_000));
    assertThat(cut.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(cut, "$.amount")).isEqualTo(15.0);
    assertThat(cut.string("$.reference"))
        .isEqualTo(
            "Insulin pen ("
                + insulinSku
                + "): Normal Sale 51000.00, 15.00% below the 30-day high of 60000.00");
    tenantWide.put("/api/v1/products/" + insulin, productBody(insulin, 57_000)).expect(200);
    Response cell =
        tenantWide.put("/api/v1/pricing-plans/normal/prices/" + insulin, "{\"price\":50000}");
    assertThat(cell.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    // api#150: measured from the 60000 of the last 30 days, not the 57000 just before.
    assertThat(money(cell, "$.amount")).isEqualTo(16.67);

    String singles =
        admin.post("/api/v1/categories", "{\"name\":\"Singles\"}").expect(201).string("$.data.uid");
    String tablet = productIn(singles, "Paracetamol single", 100, 40);
    String bulk = "{\"percent\":-20,\"roundTo\":0,\"categoryUid\":\"%s\"}".formatted(singles);
    Response refused = tenantWide.post("/api/v1/pricing-plans/normal/bulk", bulk);
    assertThat(refused.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(refused, "$.amount")).isEqualTo(20.0);
    assertThat(refused.string("$.reference"))
        .startsWith(
            "Paracetamol single ("
                + sku(tablet)
                + "): Normal Sale 80.00, 20.00% below the 30-day high of 100.00 #");
    assertThat(refused.json().<List<String>>read("$.items"))
        .containsExactly(
            "Paracetamol single ("
                + sku(tablet)
                + "): Normal Sale 80.00, 20.00% below the 30-day high of 100.00");
    tenantWide
        .post(
            "/api/v1/pricing-plans/normal/bulk",
            bulk,
            "X-Approval",
            approveFor(tenantWide, refused))
        .expect(200);
    assertThat(normalOf(tablet)).isEqualTo(80.0);

    Response imported =
        tenantWide.upload(
            "/api/v1/products/import",
            "products.csv",
            ("Code,Name,Cost,Price\n" + insulinSku + ",Insulin pen,30000,40000\n")
                .getBytes(StandardCharsets.UTF_8));
    assertThat(imported.expect(200).read("$.data.saved", Boolean.class)).isFalse();
    assertThat(imported.string("$.data.approvals[0].action")).isEqualTo("DEEP_PRICE");
    assertThat(money(imported, "$.data.approvals[0].amount")).isEqualTo(33.34);
  }

  // ------------------------------------------------------------------ api#150

  @Test
  @DisplayName(
      "api#150: a Normal cut is judged against the highest Normal of the last 30 days, so small"
          + " steps add up: the save that crosses the maximum asks for DEEP_PRICE; a raise below"
          + " the high does not")
  void normalCutsInStepsAddUp() {
    String pen = product("Steps pen", 1_000, 600);
    String penSku = sku(pen);
    String normal = "/api/v1/pricing-plans/normal/prices/" + pen;
    tenantWide.put(normal, "{\"price\":920}").expect(200);
    // 850 is 7.6% below 920 but 15% below the 1000 of the last 30 days.
    Response crossing = tenantWide.put(normal, "{\"price\":850}");
    assertThat(crossing.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(crossing, "$.amount")).isEqualTo(15.0);
    assertThat(crossing.string("$.reference"))
        .isEqualTo(
            "Steps pen ("
                + penSku
                + "): Normal Sale 850.00, 15.00% below the 30-day high of 1000.00");
    tenantWide
        .put(normal, "{\"price\":850}", "X-Approval", approveFor(tenantWide, crossing))
        .expect(200);
    assertThat(normalOf(pen)).isEqualTo(850.0);
    // The next small step is still past the maximum below the high: it asks again (product form).
    Response next = tenantWide.put("/api/v1/products/" + pen, productBody(pen, 840));
    assertThat(next.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    assertThat(money(next, "$.amount")).isEqualTo(16.0);
    // A raise is not a cut, even while it stays below the high.
    tenantWide.put(normal, "{\"price\":900}").expect(200);
    // Within the maximum of the high: free.
    tenantWide.put(normal, "{\"price\":950}").expect(200);
    tenantWide.put(normal, "{\"price\":910}").expect(200);
    // The import judges against the high too: 880 is 3.3% below 910 but 12% below 1000.
    Response imported =
        tenantWide.upload(
            "/api/v1/products/import",
            "products.csv",
            ("Code,Name,Cost,Price\n" + penSku + ",Steps pen,600,880\n")
                .getBytes(StandardCharsets.UTF_8));
    assertThat(imported.expect(200).read("$.data.saved", Boolean.class)).isFalse();
    assertThat(imported.string("$.data.approvals[0].action")).isEqualTo("DEEP_PRICE");
    assertThat(money(imported, "$.data.approvals[0].amount")).isEqualTo(12.0);
    assertThat(imported.string("$.data.approvals[0].reference"))
        .startsWith(
            "Steps pen ("
                + penSku
                + "): Normal Sale 880.00, 12.00% below the 30-day high of 1000.00");
  }

  // ------------------------------------------------------------------ below cost: received cost

  @Test
  @DisplayName(
      "round 6: the below-cost warning compares a price with the unit cost of the latest goods"
          + " receipt, not the catalogue cost; without a receipt, the catalogue cost")
  void belowCostUsesTheLatestReceivedBatch() {
    String drops = product("Received drops", 1_000, 500);
    String supplier =
        admin
            .post("/api/v1/suppliers", "{\"name\":\"Lake Zone Drugs\",\"paymentTerms\":\"NET_30\"}")
            .expect(201)
            .string("$.data.uid");
    receive(supplier, drops, "RD-1", 960, "INV-RD-1");
    // The catalogue cost stays at 500, whatever the receipt did to it.
    tenantWide.put("/api/v1/products/" + drops, productBody(drops, 1_000, 500)).expect(200);
    Response cell =
        tenantWide
            .put("/api/v1/pricing-plans/normal/prices/" + drops, "{\"price\":950}")
            .expect(200);
    assertThat(cell.string("$.warnings[0].reason")).isEqualTo("below_cost");
    assertThat(cell.read("$.warnings[0].cost", Double.class)).isEqualTo(960.0);
    assertThat(cell.string("$.warnings[0].message")).endsWith("950.00 against a cost of 960.00.");
    // A later receipt is the one that counts: at 1000, the 980 below is under it (not under the
    // first receipt's 960, nor the catalogue's 500).
    receive(supplier, drops, "RD-2", 1_000, "INV-RD-2");
    tenantWide.put("/api/v1/products/" + drops, productBody(drops, 950, 500)).expect(200);
    Response raised =
        tenantWide
            .put("/api/v1/pricing-plans/normal/prices/" + drops, "{\"price\":980}")
            .expect(200);
    assertThat(raised.read("$.warnings[0].cost", Double.class)).isEqualTo(1_000.0);
    Response branch =
        manager
            .put(
                "/api/v1/branch-prices",
                "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":960}"
                    .formatted(drops, kariakoo))
            .expect(200);
    assertThat(branch.read("$.warnings[0].cost", Double.class)).isEqualTo(1_000.0);
    assertThat(branch.string("$.warnings[0].message")).contains("Normal Sale at Kariakoo");
    String plan =
        manager
            .post("/api/v1/price-lists", "{\"name\":\"Received\",\"customerType\":\"WHOLESALE\"}")
            .expect(201)
            .string("$.data.uid");
    Response planCell =
        manager
            .put("/api/v1/pricing-plans/" + plan + "/prices/" + drops, "{\"price\":940}")
            .expect(200);
    assertThat(planCell.read("$.warnings[0].cost", Double.class)).isEqualTo(1_000.0);
    assertThat(planCell.string("$.warnings[0].plan")).isEqualTo("Received");
    // Opening stock is not a goods receipt: a medicine with only opening stock keeps the
    // catalogue cost (the insulin pen: opening stock at 30000).
    tenantWide.put("/api/v1/products/" + insulin, productBody(insulin, 60_000, 58_000)).expect(200);
    Response pen =
        tenantWide
            .put("/api/v1/pricing-plans/normal/prices/" + insulin, "{\"price\":57000}")
            .expect(200);
    assertThat(pen.read("$.warnings[0].cost", Double.class)).isEqualTo(58_000.0);
  }

  /** A goods receipt of 10 units of {@code product} at {@code unitCost}, at Kariakoo. */
  private void receive(
      String supplier, String product, String batch, int unitCost, String invoice) {
    admin
        .in(tenantUid, kariakoo)
        .post(
            "/api/v1/goods-receipts",
            """
            {"supplierUid":"%s","supplierInvoiceNumber":"%s","lines":[
              {"productUid":"%s","batchNumber":"%s","expiryDate":"%s","quantity":10,"unitCost":%d}]}
            """
                .formatted(
                    supplier, invoice, product, batch, LocalDate.now().plusYears(2), unitCost))
        .expect(201);
  }

  @Test
  @DisplayName(
      "api#137: a cost-0 batch's write-off value follows the highest Normal price of the last 30"
          + " days, so lowering Normal (even with approval) does not lower it")
  void costZeroValueKeepsTheRecentNormal() {
    String drops = product("Eye drops", 400, 0);
    Api kko = admin.in(tenantUid, kariakoo);
    String batch =
        kko.post(
                "/api/v1/stock/opening",
                """
                {"productUid":"%s","batchNumber":"EYE-0","expiryDate":"%s","quantity":1,"unitCost":0}
                """
                    .formatted(drops, LocalDate.now().plusYears(1)))
            .expect(201)
            .string("$.data.batchUid");
    String found =
        """
        {"productUid":"%s","batchUid":"%s","quantityChange":1000,"reasonCode":"COUNT_CORRECTION",
         "note":"Found a carton"}
        """
            .formatted(drops, batch);
    Response first = manager.post("/api/v1/stock/adjustments", found);
    assertThat(first.expect(403).string("$.action")).isEqualTo("STOCK_WRITE_OFF");
    assertThat(money(first, "$.amount")).isEqualTo(400_000.0);

    // Normal lowered to 0.01: a cut past the maximum needs a manager now; even approved, the
    // write-off value stays at the 400 of the last 30 days.
    Response lowered =
        tenantWide.put("/api/v1/pricing-plans/normal/prices/" + drops, "{\"price\":0.01}");
    assertThat(lowered.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
    tenantWide
        .put(
            "/api/v1/pricing-plans/normal/prices/" + drops,
            "{\"price\":0.01}",
            "X-Approval",
            approveFor(tenantWide, lowered))
        .expect(200);
    Response again = manager.post("/api/v1/stock/adjustments", found);
    assertThat(again.expect(403).string("$.action")).isEqualTo("STOCK_WRITE_OFF");
    assertThat(money(again, "$.amount")).isEqualTo(400_000.0);
  }

  // ------------------------------------------------------------------ plans by date

  @Test
  @DisplayName(
      "plans out of their dates are left out of the deep-price checks: a future or expired plan"
          + " saves deep prices without approval and does not hold back a Normal raise; brought"
          + " into its dates, it asks")
  void plansOutOfTheirDates() {
    String future =
        """
        {"name":"Next month","customerType":"WHOLESALE","validFrom":"%s",
         "items":[{"productUid":"%s","minQuantity":1,"price":100}]}
        """;
    String later =
        manager
            .post("/api/v1/price-lists", future.formatted(LocalDate.now().plusDays(30), insulin))
            .expect(201)
            .string("$.data.uid");
    manager
        .post(
            "/api/v1/price-lists",
            """
            {"name":"Last month","customerType":"RETAIL","validFrom":"%s","validTo":"%s",
             "items":[{"productUid":"%s","minQuantity":1,"price":1}]}
            """
                .formatted(LocalDate.now().minusDays(40), LocalDate.now().minusDays(1), insulin))
        .expect(201);
    manager
        .put(
            "/api/v1/pricing-plans/" + later + "/prices/" + insulin + "?minQuantity=5",
            "{\"price\":50}")
        .expect(200);
    // Their prices of 100 and 1 do not count against a Normal raise.
    tenantWide.put("/api/v1/products/" + insulin, productBody(insulin, 62_000)).expect(200);
    // Brought into its dates: switched on, every price counts.
    Response now =
        manager.put("/api/v1/price-lists/" + later, future.formatted(LocalDate.now(), insulin));
    assertThat(now.expect(403).string("$.action")).isEqualTo("DEEP_PRICE");
  }

  // ------------------------------------------------------------------ api#142

  @Test
  @DisplayName(
      "api#142: a price save that waits past the lock timeout on another one holding the medicine"
          + " answers 409 prices_busy; an import says the same, not 'contact support'")
  void pricesBusy() throws Exception {
    try (Connection held = dataSource.getConnection()) {
      held.setAutoCommit(false);
      try (PreparedStatement scope =
          held.prepareStatement("select set_config('pharmacy.tenant_uid', ?, true)")) {
        scope.setString(1, tenantUid);
        scope.execute();
      }
      try (PreparedStatement lock =
          held.prepareStatement(
              "select uid from catalogue.products where uid = ?::uuid for no key update")) {
        lock.setString(1, insulin);
        assertThat(lock.executeQuery().next()).isTrue();
      }
      Response busy =
          manager.put(
              "/api/v1/branch-prices",
              "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":59000}"
                  .formatted(insulin, kariakoo));
      assertThat(busy.expect(409).string("$.reason")).isEqualTo("prices_busy");
      assertThat(busy.string("$.detail"))
          .isEqualTo(
              "Another price change for these medicines is still saving. Try again in a moment.");
      assertThat(busy.read("$.retryAfterSeconds", Integer.class)).isEqualTo(1);
      Response imported =
          tenantWide.upload(
              "/api/v1/products/import",
              "products.csv",
              ("Code,Name,Cost,Price\n" + insulinSku + ",Insulin pen,30000,61000\n")
                  .getBytes(StandardCharsets.UTF_8));
      assertThat(imported.expect(200).read("$.data.saved", Boolean.class)).isFalse();
      assertThat(imported.json().<List<String>>read("$.data.problems[*].reason"))
          .containsExactly("prices_busy");
      held.rollback();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
    // Once the other save ends, the same request goes through.
    manager
        .put(
            "/api/v1/branch-prices",
            "{\"productUid\":\"%s\",\"branchUid\":\"%s\",\"price\":59000}"
                .formatted(insulin, kariakoo))
        .expect(200);
  }

  // ------------------------------------------------------------------ helpers

  private String sale(String key, int discountPercent) {
    return saleOf(key, insulin, discountPercent, 60_000);
  }

  private static String saleOf(String key, String product, int discountPercent, int paid) {
    return """
        {"idempotencyKey":"%s","discountPercent":%d,"lines":[{"productUid":"%s","quantity":1}],
         "payments":[{"method":"CASH","amount":%d}]}
        """
        .formatted(key, discountPercent, product, paid);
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

  /** A product with stock at {@code branch}. */
  private String product(String name, int price, int cost, String branch) {
    String uid = product(name, price, cost);
    admin
        .in(tenantUid, branch)
        .post(
            "/api/v1/stock/opening",
            """
            {"productUid":"%s","batchNumber":"B-1","expiryDate":"%s","quantity":20,"unitCost":%d}
            """
                .formatted(uid, LocalDate.now().plusYears(1), cost))
        .expect(201);
    return uid;
  }

  private String productIn(String category, String name, int price, int cost) {
    return admin
        .post(
            "/api/v1/products",
            """
            {"name":"%s","genericName":"%s","dosageForm":"TABLET","schedule":"OTC",
             "categoryUid":"%s","sellingPrice":%d,"costPrice":%d,"taxRatePercent":0}
            """
                .formatted(name, name, category, price, cost))
        .expect(201)
        .string("$.data.uid");
  }

  private String sku(String product) {
    return admin.get("/api/v1/products/" + product).expect(200).string("$.data.sku");
  }

  private double normalOf(String product) {
    return admin
        .get("/api/v1/products/" + product)
        .expect(200)
        .read("$.data.sellingPrice", Double.class);
  }

  /** The product form's body with its Normal price at {@code price}, as read now. */
  private String productBody(String product, Number price) {
    return productBody(product, price, null);
  }

  /**
   * As {@link #productBody(String, Number)}, its catalogue cost at {@code cost} (null: as read).
   */
  private String productBody(String product, Number price, Number cost) {
    Response current = admin.get("/api/v1/products/" + product).expect(200);
    return """
        {"name":"%s","genericName":"%s","sku":"%s","dosageForm":"%s","schedule":"OTC",
         "sellingPrice":%s,"costPrice":%s,"taxRatePercent":0,"active":true,"version":%d}
        """
        .formatted(
            current.string("$.data.name"),
            current.string("$.data.genericName"),
            current.string("$.data.sku"),
            current.string("$.data.dosageForm"),
            price,
            cost != null ? cost : current.read("$.data.costPrice", Double.class),
            current.read("$.data.version", Integer.class));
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
            "/api/v1/approvals", approval(action, amount, reference, adminEmail, ADMIN_PASSWORD))
        .expect(201)
        .string("$.data.token");
  }

  /**
   * The manager {@code login} approves, on the screen of {@code at}, what {@code refused} asked.
   */
  private String approveAs(Api at, Response refused, String login) {
    return at.post(
            "/api/v1/approvals",
            approval(
                refused.string("$.action"),
                money(refused, "$.amount"),
                refused.optional("$.reference"),
                login,
                STAFF_PASSWORD))
        .expect(201)
        .string("$.data.token");
  }

  private static String approval(
      String action, Number amount, String reference, String login, String password) {
    return "{\"action\":\"%s\",\"amount\":%s,\"reference\":%s,\"login\":\"%s\",\"password\":\"%s\"}"
        .formatted(
            action, amount, reference == null ? "null" : "\"" + reference + "\"", login, password);
  }

  private static String q(String uid) {
    return "\"" + uid + "\"";
  }

  private static double money(Response response, String path) {
    Object value = response.json().read(path);
    return value instanceof Number number
        ? number.doubleValue()
        : Double.parseDouble((String) value);
  }
}
