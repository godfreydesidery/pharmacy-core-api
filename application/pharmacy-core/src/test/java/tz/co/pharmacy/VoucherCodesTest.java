package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;
import tz.co.pharmacy.support.Staff;

/**
 * A voucher's code spends it, so only the answer that issues it carries it in full (QA-SALES-5,
 * api#114) and the tenant export carries it nowhere (QA-PRIV-3, api#115). The customer still pays
 * with it at any till by typing it.
 */
class VoucherCodesTest extends IntegrationTest {

  private static final String ADMIN_PASSWORD = "Admin#2026x-strong";
  private static final String MANAGER_PASSWORD = "Manager#2026x-strong";
  private static final String CASHIER_PASSWORD = "Cashier#2026x-strong";
  private static final String CODE = "GIFTVC7K2Q99";
  private static final String MASKED = "••••2Q99";

  @Autowired DataSource dataSource;
  @Autowired PlatformTransactionManager transactions;

  private Api anonymous;
  private Api admin;
  private Api manager;
  private Api cashier;
  private Api otherCashier;
  private Api otherManager;
  private String tenant;
  private String adminEmail;
  private String product;

  @BeforeEach
  void pharmacy() {
    anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "VC" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    adminEmail = code.toLowerCase() + "@test.local";
    tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Vouchers %s","legalName":"Vouchers %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Neema Owner","email":"%s","password":"%s"}}
                """
                    .formatted(code, code, code, adminEmail, ADMIN_PASSWORD))
            .expect(201)
            .string("$.data.uid");
    admin = anonymous.as(anonymous.signIn(adminEmail, ADMIN_PASSWORD)).in(tenant, null);
    String hq =
        admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    String second =
        admin
            .post("/api/v1/branches", "{\"code\":\"B2\",\"name\":\"Second branch\"}")
            .expect(201)
            .string("$.data.uid");
    manager = member("Juma Manager", "BRANCH_MANAGER", MANAGER_PASSWORD, hq);
    cashier = member("Till Cashier", "CASHIER", CASHIER_PASSWORD, hq);
    otherCashier = member("Second Cashier", "CASHIER", CASHIER_PASSWORD, second);
    otherManager = member("Second Manager", "BRANCH_MANAGER", MANAGER_PASSWORD, second);

    String supplier =
        admin
            .post("/api/v1/suppliers", "{\"name\":\"Lake Zone Drugs\",\"paymentTerms\":\"NET_30\"}")
            .expect(201)
            .string("$.data.uid");
    product =
        admin
            .post(
                "/api/v1/products",
                """
                {"name":"Vitamin C 500mg","genericName":"Ascorbic acid","dosageForm":"TABLET",
                 "schedule":"OTC","sellingPrice":1000,"costPrice":400,"taxRatePercent":0}
                """)
            .expect(201)
            .string("$.data.uid");
    for (String branch : List.of(hq, second)) {
      admin
          .in(tenant, branch)
          .post(
              "/api/v1/goods-receipts",
              """
              {"supplierUid":"%s","supplierInvoiceNumber":"%s","lines":[
                {"productUid":"%s","batchNumber":"B-1","expiryDate":"%s","quantity":50,"unitCost":400}]}
              """
                  .formatted(
                      supplier,
                      "INV-" + UUID.randomUUID().toString().substring(0, 8),
                      product,
                      LocalDate.now().plusYears(2)))
          .expect(201);
    }
  }

  @Test
  @DisplayName("QA-SALES-5: a cashier may not list vouchers, at its own branch or any other")
  void cashierCannotListVouchers() {
    manager
        .post("/api/v1/vouchers", "{\"code\":\"%s\",\"value\":10000}".formatted(CODE))
        .expect(201);
    for (Api till : List.of(cashier, otherCashier)) {
      Response refused = till.get("/api/v1/vouchers?limit=50");
      assertThat(refused.expect(403).string("$.reason")).isEqualTo("forbidden");
      assertThat(refused.body()).doesNotContain(CODE);
    }
  }

  @Test
  @DisplayName("QA-SALES-5: only the issuing answer carries the full code; lists and void mask it")
  void onlyTheIssueAnswerCarriesTheCode() {
    Response issued =
        manager
            .post(
                "/api/v1/vouchers",
                "{\"code\":\"%s\",\"value\":10000,\"holderName\":\"Asha\"}".formatted(CODE))
            .expect(201);
    assertThat(issued.string("$.data.code")).isEqualTo(CODE);
    String generated =
        manager.post("/api/v1/vouchers", "{\"value\":5000}").expect(201).string("$.data.code");
    assertThat(generated).matches("V-[A-Z2-9]{4}-[A-Z2-9]{4}");

    // Whoever may see the list (the owner, a manager here or at another branch): masked codes.
    for (Api viewer : List.of(admin, manager, otherManager)) {
      Response list = viewer.get("/api/v1/vouchers?limit=50").expect(200);
      List<String> codes = list.json().read("$.data.items[*].code");
      assertThat(codes)
          .containsExactlyInAnyOrder(MASKED, "••••" + generated.substring(generated.length() - 4));
      assertThat(list.body()).doesNotContain(CODE).doesNotContain(generated);
    }

    // The void answer masks it too, and so does the refusal to void it again.
    String uid = issued.string("$.data.uid");
    String reason = "{\"reason\":\"Customer changed their mind\"}";
    Response asked = manager.post("/api/v1/vouchers/" + uid + "/void", reason).expect(403);
    assertThat(asked.string("$.reference")).isEqualTo("Voucher " + MASKED);
    String token = approve("VOUCHER_VOID", 10_000, asked.string("$.reference"));
    Response voided =
        manager.post("/api/v1/vouchers/" + uid + "/void", reason, "X-Approval", token).expect(200);
    assertThat(voided.string("$.data.code")).isEqualTo(MASKED);
    Response again = manager.post("/api/v1/vouchers/" + uid + "/void", reason).expect(422);
    assertThat(again.string("$.reason")).isEqualTo("voucher_not_active");
    assertThat(again.body()).doesNotContain(CODE);
  }

  @Test
  @DisplayName("QA-SALES-5: the code the holder types still pays at any branch's till")
  void typedCodeStillPays() {
    manager
        .post("/api/v1/vouchers", "{\"code\":\"%s\",\"value\":3000}".formatted(CODE))
        .expect(201);
    // Another branch's cashier learns nothing from the API, but takes the code the holder gives.
    assertThat(otherCashier.get("/api/v1/vouchers").expect(403).string("$.reason"))
        .isEqualTo("forbidden");
    sell(otherCashier, 2, "{\"method\":\"VOUCHER\",\"amount\":2000,\"reference\":\"%s\"}", CODE)
        .expect(201);
    // Typed in lower case at the other till: the same voucher.
    sell(
            cashier,
            1,
            "{\"method\":\"VOUCHER\",\"amount\":1000,\"reference\":\"%s\"}",
            "giftvc7k2q99")
        .expect(201);
    Response list = manager.get("/api/v1/vouchers").expect(200);
    assertThat(list.string("$.data.items[0].code")).isEqualTo(MASKED);
    assertThat(list.string("$.data.items[0].status")).isEqualTo("SPENT");
    // A masked code pays nothing.
    manager.post("/api/v1/vouchers", "{\"code\":\"OTHERVC55AB\",\"value\":3000}").expect(201);
    Response masked =
        sell(
            cashier,
            1,
            "{\"method\":\"VOUCHER\",\"amount\":1000,\"reference\":\"%s\"}",
            "••••55AB");
    assertThat(masked.expect(422).string("$.reason")).isEqualTo("voucher_not_found");
  }

  @Test
  @DisplayName("QA-PRIV-3: the export leaves out the replay cache and carries no full voucher code")
  void exportCarriesNoVoucherCode() throws IOException {
    manager
        .post(
            "/api/v1/vouchers",
            "{\"code\":\"%s\",\"value\":10000,\"paidBy\":\"CASH\"}".formatted(CODE),
            "Idempotency-Key",
            UUID.randomUUID().toString())
        .expect(201);
    // The replay cache holds the full answer: the reason it stays out of the export.
    Long cached =
        new TransactionTemplate(transactions)
            .execute(
                status ->
                    scoped()
                        .queryForObject(
                            "select count(*) from platform.idempotency_keys"
                                + " where request_path = '/api/v1/vouchers'"
                                + " and response_body like '%"
                                + CODE
                                + "%'",
                            Long.class));
    assertThat(cached).isEqualTo(1L);
    // Paid with and refunded onto: the code is the payment's and the refund's reference.
    Response sale =
        sell(cashier, 1, "{\"method\":\"VOUCHER\",\"amount\":1000,\"reference\":\"%s\"}", CODE)
            .expect(201);
    manager
        .post(
            "/api/v1/sales/" + sale.string("$.data.uid") + "/returns",
            """
            {"reason":"Changed mind","lines":[{"saleLineUid":"%s","quantity":1}]}
            """
                .formatted(sale.string("$.data.lines[0].uid")))
        .expect(201);

    Map<String, String> zip = unzip(admin.fullExport("/api/v1/data-export"));
    assertThat(zip.keySet()).noneMatch(name -> name.contains("idempotency_keys"));
    assertThat(zip.get("manifest.json")).doesNotContain("platform.idempotency_keys");
    zip.forEach((name, content) -> assertThat(content).as(name).doesNotContainIgnoringCase(CODE));
    assertThat(zip.get("sales/vouchers.csv")).contains(MASKED);
    assertThat(zip.get("sales/sale_payments.csv")).contains(MASKED);
    assertThat(zip.get("sales/sale_return_refunds.csv")).contains(MASKED);
    assertThat(zip.get("audit/entries.csv")).contains(MASKED);
  }

  // ------------------------------------------------------------------ helpers

  private Api member(String name, String role, String password, String branch) {
    Staff.Login login = Staff.login(admin, anonymous, name, role, password, branch);
    return anonymous.as(anonymous.signIn(login.signIn(), password)).in(tenant, branch);
  }

  private Response sell(Api at, int quantity, String payment, String code) {
    return at.post(
        "/api/v1/sales",
        """
        {"idempotencyKey":"%s","lines":[{"productUid":"%s","quantity":%d}],"payments":[%s]}
        """
            .formatted(UUID.randomUUID(), product, quantity, payment.formatted(code)));
  }

  private String approve(String action, long amount, String reference) {
    return manager
        .post(
            "/api/v1/approvals",
            "{\"action\":\"%s\",\"amount\":%d,\"reference\":\"%s\",\"login\":\"%s\",\"password\":\"%s\"}"
                .formatted(action, amount, reference, adminEmail, ADMIN_PASSWORD))
        .expect(201)
        .string("$.data.token");
  }

  private JdbcTemplate scoped() {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    jdbc.queryForObject("select set_config('pharmacy.tenant_uid', ?, true)", String.class, tenant);
    return jdbc;
  }

  private static Map<String, String> unzip(byte[] bytes) throws IOException {
    Map<String, String> files = new HashMap<>();
    try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
      ZipEntry entry;
      while ((entry = zip.getNextEntry()) != null) {
        files.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
      }
    }
    return files;
  }
}
