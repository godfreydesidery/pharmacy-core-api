package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;
import static tz.co.pharmacy.support.Api.eventually;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.time.ZoneId;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tz.co.pharmacy.modules.tenancy.ports.inbound.TenantService;
import tz.co.pharmacy.modules.tenancy.ports.inbound.TenantView;
import tz.co.pharmacy.platform.kernel.ExecutionContext;
import tz.co.pharmacy.platform.persistence.TenantContext;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;
import tz.co.pharmacy.support.Staff;

/**
 * A voucher's code spends it, so only the answer that issues it carries it in full (QA-SALES-5,
 * api#114): not the voucher list, a sale or return paid with it, the audit trail and the owners'
 * digest, or the ledger health check. The tenant export carries it nowhere (QA-PRIV-3, api#115).
 * The customer still pays with it at any till by typing it, and a refund still goes back onto it.
 */
class VoucherCodesTest extends IntegrationTest {

  private static final String ADMIN_PASSWORD = "Admin#2026x-strong";
  private static final String MANAGER_PASSWORD = "Manager#2026x-strong";
  private static final String CASHIER_PASSWORD = "Cashier#2026x-strong";
  private static final String CODE = "GIFTVC7K2Q99";
  private static final String MASKED = "••••2Q99";

  @Autowired DataSource dataSource;
  @Autowired PlatformTransactionManager transactions;
  @Autowired ApplicationContext context;
  @Autowired TenantService tenantService;

  @Value("${spring.datasource.url}")
  String url;

  @Value("${pharmacy.database.owner-username}")
  String owner;

  @Value("${pharmacy.database.owner-password}")
  String ownerPassword;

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

  @Test
  @DisplayName(
      "QA-SALES-5: a sale and its return show a voucher's code masked; the refund still lands")
  void saleAndReturnMaskTheCode() {
    manager
        .post("/api/v1/vouchers", "{\"code\":\"%s\",\"value\":3000}".formatted(CODE))
        .expect(201);
    Response sold =
        sell(cashier, 1, "{\"method\":\"VOUCHER\",\"amount\":1000,\"reference\":\"%s\"}", CODE)
            .expect(201);
    assertThat(sold.string("$.data.payments[0].reference")).isEqualTo(MASKED);
    assertThat(sold.body()).doesNotContain(CODE);
    String sale = sold.string("$.data.uid");
    for (Api viewer : List.of(cashier, otherCashier, manager)) {
      Response shown = viewer.get("/api/v1/sales/" + sale);
      if (shown.status() == 200) {
        assertThat(shown.string("$.data.payments[0].reference")).isEqualTo(MASKED);
      }
      assertThat(shown.body()).doesNotContain(CODE);
    }

    Response returned =
        manager
            .post(
                "/api/v1/sales/" + sale + "/returns",
                """
                {"reason":"Changed mind","lines":[{"saleLineUid":"%s","quantity":1}]}
                """
                    .formatted(sold.string("$.data.lines[0].uid")))
            .expect(201);
    List<String> references =
        returned.json().read("$.data.refunds[?(@.method == 'VOUCHER')].reference");
    assertThat(references).containsExactly(MASKED);
    assertThat(returned.body()).doesNotContain(CODE);
    // The stored reference still names the voucher: the refund went back onto it.
    Response list = manager.get("/api/v1/vouchers").expect(200);
    Object balance = list.json().read("$.data.items[0].balance");
    assertThat(Double.parseDouble(String.valueOf(balance))).isEqualTo(3000.0);
  }

  @Test
  @DisplayName("QA-SALES-5: the audit trail and the owners' digest show a voucher's code masked")
  void auditAndDigestMaskTheCode() throws Exception {
    manager
        .post("/api/v1/vouchers", "{\"code\":\"%s\",\"value\":10000}".formatted(CODE))
        .expect(201);
    Response sold =
        sell(cashier, 1, "{\"method\":\"VOUCHER\",\"amount\":1000,\"reference\":\"%s\"}", CODE)
            .expect(201);
    manager
        .post(
            "/api/v1/sales/" + sold.string("$.data.uid") + "/returns",
            """
            {"reason":"Changed mind","lines":[{"saleLineUid":"%s","quantity":1}]}
            """
                .formatted(sold.string("$.data.lines[0].uid")))
        .expect(201);

    // Issued, spent and credited back: every entry labelled and valued with the masked code.
    Response vouchers = admin.get("/api/v1/audit?entityType=Voucher&limit=50").expect(200);
    List<String> labels = vouchers.json().read("$.data.items[*].label");
    assertThat(labels).hasSizeGreaterThanOrEqualTo(3).containsOnly(MASKED);
    List<String> codes = vouchers.json().read("$.data.items[?(@.after.code)].after.code");
    assertThat(codes).containsExactly(MASKED);
    assertThat(vouchers.body()).doesNotContainIgnoringCase(CODE);
    Response refunds = admin.get("/api/v1/audit?entityType=SaleReturnRefund").expect(200);
    List<String> refundReferences =
        refunds.json().read("$.data.items[?(@.after.method == 'VOUCHER')].after.reference");
    assertThat(refundReferences).containsExactly(MASKED);
    assertThat(refunds.body()).doesNotContainIgnoringCase(CODE);
    assertThat(admin.get("/api/v1/audit?limit=100").expect(200).body())
        .doesNotContainIgnoringCase(CODE);
    // The stored trail stays complete: it is masked as it is read.
    Long stored =
        new TransactionTemplate(transactions)
            .execute(
                status ->
                    scoped()
                        .queryForObject(
                            "select count(*) from audit.entries where entity_type = 'Voucher'"
                                + " and after->>'code' = '"
                                + CODE
                                + "'",
                            Long.class));
    assertThat(stored).isEqualTo(1L);

    assertThat(digest(LocalDate.now(ZoneId.of("Africa/Dar_es_Salaam")))).isTrue();
    eventually(
        () -> admin.get("/api/v1/notifications?limit=20").body().contains("sensitive actions"));
    String inbox = admin.get("/api/v1/notifications?limit=20").expect(200).body();
    // The in-app notice counts; the email lists each action.
    assertThat(inbox).contains("Vouchers issued: 1").doesNotContainIgnoringCase(CODE);
    List<String> emails =
        admin
            .get("/api/v1/notification-deliveries?channel=EMAIL&limit=20")
            .expect(200)
            .json()
            .read("$.data.items[?(@.templateKey == 'tenant.sensitive_digest')].uid");
    assertThat(emails).hasSize(1);
    assertThat(
            admin
                .get("/api/v1/notification-deliveries/" + emails.getFirst())
                .expect(200)
                .string("$.data.body"))
        .contains("Voucher " + MASKED)
        .doesNotContainIgnoringCase(CODE);
  }

  @Test
  @DisplayName("QA-SALES-5: the ledger health check names an unposted voucher by its masked code")
  void ledgerHealthMasksTheCode() throws Exception {
    String uid =
        manager
            .post("/api/v1/vouchers", "{\"code\":\"%s\",\"value\":10000}".formatted(CODE))
            .expect(201)
            .string("$.data.uid");
    // Posted after commit; then an hour old, and its journal entry lost.
    eventually(
        () ->
            ownerCount(
                    "select count(*) from finance.journal_entries where source_uid = ?::uuid", uid)
                > 0);
    owner(
        "update sales.vouchers set created_at = now() - interval '1 hour' where uid = ?::uuid",
        uid);
    owner(
        "delete from finance.journal_lines where entry_id in (select id from finance.journal_entries"
            + " where source_uid = ?::uuid)",
        uid);
    owner("delete from finance.journal_entries where source_uid = ?::uuid", uid);

    Response report = admin.get("/api/v1/finance/reconciliation").expect(200);
    List<String> numbers = report.json().read("$.data[?(@.sourceType == 'VOUCHER')].number");
    assertThat(numbers).containsExactly(MASKED);
    assertThat(report.body()).doesNotContainIgnoringCase(CODE);
  }

  // ------------------------------------------------------------------ chosen codes, guessing

  @Test
  @DisplayName("QA-SALES-3: a chosen code needs 8+ letters and digits, not one repeated, not a run")
  void weakChosenCodesAreRefused() {
    for (String[] weak :
        new String[][] {
          {"AAAA", "too_short"},
          {"GIFT-7K", "too_short"},
          {"AAAAAAAA", "one_character"},
          {"1111-1111", "one_character"},
          {"12345678", "sequential"},
          {"HGFEDCBA", "sequential"},
          {"abcdefghij", "sequential"}
        }) {
      Response refused =
          manager.post("/api/v1/vouchers", "{\"code\":\"%s\",\"value\":1000}".formatted(weak[0]));
      assertThat(refused.expect(422).string("$.reason")).as(weak[0]).isEqualTo("weak_voucher_code");
      assertThat(refused.string("$.rule")).as(weak[0]).isEqualTo(weak[1]);
      assertThat(refused.string("$.field")).isEqualTo("code");
      assertThat(refused.read("$.minLength", Integer.class)).isEqualTo(8);
    }
    manager.post("/api/v1/vouchers", "{\"code\":\"GIFT-2Q99-7K\",\"value\":1000}").expect(201);
  }

  @Test
  @DisplayName(
      "QA-SALES-3: after 5 wrong codes a cashier waits (429), even with a right code; others do not")
  void wrongCodesAreThrottled() {
    manager
        .post("/api/v1/vouchers", "{\"code\":\"%s\",\"value\":3000}".formatted(CODE))
        .expect(201);
    String payment = "{\"method\":\"VOUCHER\",\"amount\":1000,\"reference\":\"%s\"}";
    for (int i = 0; i < 5; i++) {
      Response wrong = sell(cashier, 1, payment, "WRONGCODE" + i).expect(422);
      assertThat(wrong.string("$.reason")).isEqualTo("voucher_not_found");
    }
    Response locked = sell(cashier, 1, payment, CODE);
    assertThat(locked.expect(429).string("$.reason")).isEqualTo("voucher_attempts_exceeded");
    assertThat(locked.read("$.retryAfterSeconds", Integer.class)).isPositive();
    assertThat(locked.header("Retry-After")).isNotBlank();
    // Another cashier at another branch is not held back.
    sell(otherCashier, 1, payment, CODE).expect(201);
  }

  // ------------------------------------------------------------------ lost voucher

  @Test
  @DisplayName(
      "owner: a lost voucher is voided and reissued: new code once, linked both ways, 2300 unchanged")
  void lostVoucherIsReissued() {
    String old =
        manager
            .post(
                "/api/v1/vouchers",
                "{\"code\":\"%s\",\"value\":10000,\"holderName\":\"Asha\"}".formatted(CODE))
            .expect(201)
            .string("$.data.uid");
    sell(cashier, 1, "{\"method\":\"VOUCHER\",\"amount\":1000,\"reference\":\"%s\"}", CODE)
        .expect(201);
    eventually(() -> ledger("2300") == 9_000.0);

    Response noReason = manager.post("/api/v1/vouchers/" + old + "/reissue", "{}").expect(422);
    assertThat(noReason.string("$.reason")).isEqualTo("reason_required");
    // A manager of another branch does not find it; a cashier may not reissue.
    otherManager.post("/api/v1/vouchers/" + old + "/reissue", "{\"reason\":\"Lost\"}").expect(404);
    cashier.post("/api/v1/vouchers/" + old + "/reissue", "{\"reason\":\"Lost\"}").expect(403);

    Response reissued =
        manager
            .post("/api/v1/vouchers/" + old + "/reissue", "{\"reason\":\"Holder lost the card\"}")
            .expect(201);
    String code = reissued.string("$.data.code");
    String uid = reissued.string("$.data.uid");
    assertThat(code).matches("V-[A-Z2-9]{4}-[A-Z2-9]{4}");
    assertThat(reissued.read("$.data.balance", Double.class)).isEqualTo(9_000.0);
    assertThat(reissued.read("$.data.initialValue", Double.class)).isEqualTo(9_000.0);
    assertThat(reissued.string("$.data.holderName")).isEqualTo("Asha");
    assertThat(reissued.string("$.data.paidBy")).isEqualTo("REISSUE");
    assertThat(reissued.string("$.data.replacesVoucherUid")).isEqualTo(old);
    assertThat(reissued.body()).doesNotContain(CODE);

    // The list: the old voucher void and pointing at the new one; codes masked.
    Response list = manager.get("/api/v1/vouchers?limit=50").expect(200);
    assertThat(list.json().read("$.data.items[?(@.uid == '%s')].status".formatted(old), List.class))
        .containsExactly("VOID");
    assertThat(
            list.json()
                .read(
                    "$.data.items[?(@.uid == '%s')].replacedByVoucherUid".formatted(old),
                    List.class))
        .containsExactly(uid);
    assertThat(list.body()).doesNotContain(CODE).doesNotContain(code);

    // The old code pays nothing; the new one pays.
    Response oldCode =
        sell(cashier, 1, "{\"method\":\"VOUCHER\",\"amount\":1000,\"reference\":\"%s\"}", CODE);
    assertThat(oldCode.expect(422).string("$.reason")).isEqualTo("voucher_not_active");
    sell(cashier, 2, "{\"method\":\"VOUCHER\",\"amount\":2000,\"reference\":\"%s\"}", code)
        .expect(201);
    // Nothing more to reissue on the old one.
    assertThat(
            manager
                .post("/api/v1/vouchers/" + old + "/reissue", "{\"reason\":\"Again\"}")
                .expect(422)
                .string("$.reason"))
        .isEqualTo("voucher_not_active");

    // The books: the reissue moved 9,000 inside 2300 (Dr and Cr), under the new voucher's entry;
    // what is outstanding is what is left on the new voucher.
    eventually(() -> ledger("2300") == 7_000.0);
    List<Object> moved =
        admin
            .get("/api/v1/journal?limit=100")
            .expect(200)
            .json()
            .read(
                "$.data.items[?(@.sourceType == 'VOUCHER' && @.description =~ /.*reissued.*/)]"
                    + ".lines[*].accountCode");
    assertThat(moved).containsExactly("2300", "2300");
    assertThat(admin.get("/api/v1/finance/reconciliation").expect(200).body()).doesNotContain(uid);

    // Audited, with masked codes only.
    Response audit = admin.get("/api/v1/audit?action=VOUCHER_REISSUED&limit=10").expect(200);
    assertThat(audit.json().read("$.data.items", List.class)).hasSize(1);
    assertThat(audit.body())
        .contains("Holder lost the card")
        .doesNotContainIgnoringCase(CODE)
        .doesNotContain(code);
  }

  @Test
  @DisplayName(
      "QA-SALES-7 (api#148): a return of a sale paid by a since reissued voucher refunds onto the"
          + " voucher the customer now holds; the old one stays void at 0 and 2300 agrees")
  void refundFollowsTheReissue() {
    String old =
        manager
            .post("/api/v1/vouchers", "{\"code\":\"%s\",\"value\":5000}".formatted(CODE))
            .expect(201)
            .string("$.data.uid");
    Response sold =
        sell(cashier, 3, "{\"method\":\"VOUCHER\",\"amount\":3000,\"reference\":\"%s\"}", CODE)
            .expect(201);
    String sale = sold.string("$.data.uid");
    String line = sold.string("$.data.lines[0].uid");

    String first =
        manager
            .post("/api/v1/vouchers/" + old + "/reissue", "{\"reason\":\"Lost\"}")
            .expect(201)
            .string("$.data.uid");
    // The balance moved: shown on the new voucher only.
    assertThat(balanceOf(old)).isEqualTo(0.0);
    assertThat(balanceOf(first)).isEqualTo(2_000.0);

    String returnOne =
        """
        {"reason":"Changed mind","lines":[{"saleLineUid":"%s","quantity":1}]}
        """
            .formatted(line);
    manager.post("/api/v1/sales/" + sale + "/returns", returnOne).expect(201);
    assertThat(balanceOf(first)).isEqualTo(3_000.0);
    assertThat(balanceOf(old)).isEqualTo(0.0);

    // Lost again: the next refund follows the chain to the newest voucher.
    String second =
        manager
            .post("/api/v1/vouchers/" + first + "/reissue", "{\"reason\":\"Lost again\"}")
            .expect(201)
            .string("$.data.uid");
    manager.post("/api/v1/sales/" + sale + "/returns", returnOne).expect(201);
    assertThat(balanceOf(second)).isEqualTo(4_000.0);
    assertThat(balanceOf(first)).isEqualTo(0.0);
    assertThat(balanceOf(old)).isEqualTo(0.0);

    // The liability the books hold is the one active voucher's balance.
    eventually(() -> ledger("2300") == 4_000.0);
  }

  @Test
  @DisplayName(
      "api#148 follow-up: a refund put onto a reissued voucher's replacement names the replacement"
          + " (masked) on its refund line, not the lost voucher")
  void refundLineNamesTheVoucherCredited() {
    String old =
        manager
            .post("/api/v1/vouchers", "{\"code\":\"%s\",\"value\":5000}".formatted(CODE))
            .expect(201)
            .string("$.data.uid");
    Response sold =
        sell(cashier, 3, "{\"method\":\"VOUCHER\",\"amount\":3000,\"reference\":\"%s\"}", CODE)
            .expect(201);
    String sale = sold.string("$.data.uid");
    String line = sold.string("$.data.lines[0].uid");
    String returnOne =
        """
        {"reason":"Changed mind","lines":[{"saleLineUid":"%s","quantity":1}]}
        """
            .formatted(line);

    // Before any reissue the line names the voucher spent.
    Response before = manager.post("/api/v1/sales/" + sale + "/returns", returnOne).expect(201);
    assertThat(before.string("$.data.refunds[0].reference")).isEqualTo(MASKED);
    assertThat(before.optional("$.data.refunds[0].originalReference")).isNull();

    String newCode =
        manager
            .post("/api/v1/vouchers/" + old + "/reissue", "{\"reason\":\"Lost\"}")
            .expect(201)
            .string("$.data.code");
    String replacement = "••••" + newCode.substring(newCode.length() - 4);
    assertThat(replacement).isNotEqualTo(MASKED);

    Response after = manager.post("/api/v1/sales/" + sale + "/returns", returnOne).expect(201);
    assertThat(after.string("$.data.refunds[0].method")).isEqualTo("VOUCHER");
    assertThat(after.string("$.data.refunds[0].reference")).isEqualTo(replacement);
    // The voucher the sale was paid with is kept for the record, masked too.
    assertThat(after.string("$.data.refunds[0].originalReference")).isEqualTo(MASKED);
    assertThat(after.body()).doesNotContain(newCode).doesNotContainIgnoringCase(CODE);
    // The same in the branch's returns, the earlier return still naming the voucher it credited.
    Response listed = manager.get("/api/v1/sale-returns?limit=10").expect(200);
    List<String> references = listed.json().read("$.data.items[*].refunds[0].reference");
    assertThat(references).containsExactlyInAnyOrder(replacement, MASKED);
    assertThat(listed.body()).doesNotContain(newCode).doesNotContainIgnoringCase(CODE);
    // The refund lines' audit entries name both codes masked only.
    Response audit = admin.get("/api/v1/audit?entityType=SaleReturnRefund&limit=50").expect(200);
    assertThat(audit.json().read("$.data.items", List.class)).isNotEmpty();
    assertThat(audit.body()).doesNotContain(newCode).doesNotContainIgnoringCase(CODE);
  }

  private double balanceOf(String voucher) {
    List<Object> balance =
        manager
            .get("/api/v1/vouchers?limit=50")
            .expect(200)
            .json()
            .read("$.data.items[?(@.uid == '%s')].balance".formatted(voucher));
    return Double.parseDouble(balance.getFirst().toString());
  }

  @Test
  @DisplayName("owner: reissuing a voucher above the approval limit needs a manager")
  void reissueAboveTheLimitNeedsApproval() {
    String body = "{\"code\":\"%s\",\"value\":60000,\"holderName\":\"Asha\"}".formatted(CODE);
    Response asked = manager.post("/api/v1/vouchers", body).expect(403);
    String issuing = approve("VOUCHER", 60_000, asked.string("$.reference"));
    String old =
        manager
            .post("/api/v1/vouchers", body, "X-Approval", issuing)
            .expect(201)
            .string("$.data.uid");

    String reason = "{\"reason\":\"Lost\"}";
    Response refused = manager.post("/api/v1/vouchers/" + old + "/reissue", reason).expect(403);
    assertThat(refused.string("$.action")).isEqualTo("VOUCHER_REISSUE");
    assertThat(refused.read("$.amount", Double.class)).isEqualTo(60_000.0);
    assertThat(refused.string("$.reference")).isEqualTo("Voucher " + MASKED);
    String token = approve("VOUCHER_REISSUE", 60_000, refused.string("$.reference"));
    manager.post("/api/v1/vouchers/" + old + "/reissue", reason, "X-Approval", token).expect(201);
  }

  private double ledger(String code) {
    List<Object> balance =
        admin
            .get("/api/v1/accounts")
            .expect(200)
            .json()
            .read("$.data[?(@.code == '" + code + "')].balance");
    return balance.isEmpty() ? 0.0 : Double.parseDouble(balance.getFirst().toString());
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

  /** Sends today's digest of the pharmacy, as the scheduled job does at its hour. */
  private boolean digest(LocalDate day) {
    Object bean = AopTestUtils.getUltimateTargetObject(context.getBean("sensitiveActionsDigest"));
    UUID uid = UUID.fromString(tenant);
    TenantView view =
        ExecutionContext.callAs(
            ExecutionContext.Frame.service("test", null, null),
            () -> tenantService.find(uid).orElseThrow());
    return ExecutionContext.callAs(
        ExecutionContext.Frame.service("test", null, uid),
        () ->
            TenantContext.callAs(
                uid,
                () -> {
                  try {
                    Method send =
                        bean.getClass()
                            .getDeclaredMethod("send", TenantView.class, LocalDate.class);
                    send.setAccessible(true);
                    return (Boolean) send.invoke(bean, view, day);
                  } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                  }
                }));
  }

  /** A statement as the database owner in the pharmacy's scope (past the append-only triggers). */
  private void owner(String statement, Object... args) throws Exception {
    try (Connection c = ownerConnection();
        PreparedStatement s = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        s.setObject(i + 1, args[i]);
      }
      s.execute();
      c.commit();
    }
  }

  private long ownerCount(String query, Object... args) {
    try (Connection c = ownerConnection();
        PreparedStatement s = c.prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) {
        s.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = s.executeQuery()) {
        rs.next();
        long count = rs.getLong(1);
        c.commit();
        return count;
      }
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private Connection ownerConnection() throws java.sql.SQLException {
    Connection c = DriverManager.getConnection(url, owner, ownerPassword);
    c.setAutoCommit(false);
    try (PreparedStatement scope =
        c.prepareStatement(
            "select set_config('pharmacy.tenant_uid', ?, true),"
                + " set_config('pharmacy.erasing_tenant', ?, true)")) {
      scope.setString(1, tenant);
      scope.setString(2, tenant);
      try (ResultSet ignored = scope.executeQuery()) {
        // scoped
      }
    }
    return c;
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
