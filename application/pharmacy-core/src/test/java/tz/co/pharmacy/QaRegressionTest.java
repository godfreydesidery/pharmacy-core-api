package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;
import static tz.co.pharmacy.support.Api.eventually;
import static tz.co.pharmacy.support.Api.eventuallyValue;

import com.jayway.jsonpath.PathNotFoundException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;
import tz.co.pharmacy.support.Staff;
import tz.co.pharmacy.support.Totp;

/**
 * The defects of the regression and adversarial review of 29 Nov 2026
 * (pharmacy-core-docs/qa/regression-adversarial-2026-11-29.md), one test each, and the owner's
 * decisions of the same day: a batch is not sold on its expiry date, an approval covers only the
 * request it was given for, and cashiers do not see cost.
 */
class QaRegressionTest extends IntegrationTest {

  private static final String ADMIN_PASSWORD = "Admin#2026x-strong";
  private static final String MANAGER_PASSWORD = "Manager#2026x-strong";
  private static final String CASHIER_PASSWORD = "Cashier#2026x-strong";
  private static final ZoneId DAR = ZoneId.of("Africa/Dar_es_Salaam");

  @Autowired DataSource dataSource;
  @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

  private Api anonymous;
  private Api root;
  private String adminToken;
  private Api admin;
  private Api hq;
  private Api manager;
  private Api cashier;
  private String tenant;
  private String branch;
  private String adminEmail;
  private Staff.Login cashierLogin;
  private String supplier;

  @BeforeEach
  void pharmacy() {
    anonymous = api();
    root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "QR" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    adminEmail = code.toLowerCase() + "@test.local";
    tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Regression %s","legalName":"Regression %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Neema Owner","email":"%s","password":"%s"}}
                """
                    .formatted(code, code, code, adminEmail, ADMIN_PASSWORD))
            .expect(201)
            .string("$.data.uid");
    adminToken = anonymous.signIn(adminEmail, ADMIN_PASSWORD);
    admin = anonymous.as(adminToken).in(tenant, null);
    branch =
        admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    hq = admin.in(tenant, branch);
    Staff.Login asker =
        Staff.login(admin, anonymous, "Juma Manager", "BRANCH_MANAGER", MANAGER_PASSWORD);
    manager = anonymous.as(anonymous.signIn(asker.signIn(), MANAGER_PASSWORD)).in(tenant, branch);
    cashierLogin = Staff.login(admin, anonymous, "Till Cashier", "CASHIER", CASHIER_PASSWORD);
    cashier =
        anonymous.as(anonymous.signIn(cashierLogin.signIn(), CASHIER_PASSWORD)).in(tenant, branch);
    supplier =
        admin
            .post("/api/v1/suppliers", "{\"name\":\"Lake Zone Drugs\",\"paymentTerms\":\"NET_30\"}")
            .expect(201)
            .string("$.data.uid");
  }

  // ------------------------------------------------------------------ approvals

  @Test
  @DisplayName("QA-APPR-1: an approval covers only its request: the reference and the branch")
  void approvalIsBoundToItsRequest() {
    String body = "{\"value\":80000,\"paidBy\":\"CASH\",\"holderName\":\"Asha\"}";
    Response refused = manager.post("/api/v1/vouchers", body).expect(403);
    assertThat(refused.string("$.reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.reference")).isEqualTo("Asha");

    // Given for another voucher: refused for this one.
    String other = approve(manager, "VOUCHER", 80_000, "Juma", null);
    assertThat(
            manager
                .post("/api/v1/vouchers", body, "X-Approval", other)
                .expect(403)
                .string("$.reason"))
        .isEqualTo("approval_invalid");

    // Given at another branch: refused here.
    String second =
        admin
            .post("/api/v1/branches", "{\"code\":\"B2\",\"name\":\"Second branch\"}")
            .expect(201)
            .string("$.data.uid");
    Api elsewhere = manager.in(tenant, second);
    String there = approve(elsewhere, "VOUCHER", 80_000, "Asha", null);
    assertThat(
            manager
                .post("/api/v1/vouchers", body, "X-Approval", there)
                .expect(403)
                .string("$.reason"))
        .isEqualTo("approval_invalid");

    // Given for this voucher here: works, once.
    String right = approve(manager, "VOUCHER", 80_000, "Asha", null);
    manager.post("/api/v1/vouchers", body, "X-Approval", right).expect(201);
    assertThat(
            manager
                .post("/api/v1/vouchers", body, "X-Approval", right)
                .expect(403)
                .string("$.reason"))
        .isEqualTo("approval_invalid");
  }

  @Test
  @DisplayName("QA-AUTH-1: an approver with an authenticator app gives its code too")
  void approverGivesTheirSecondFactor() {
    Api owner = anonymous.as(adminToken);
    String secret = owner.post("/api/v1/auth/2fa/setup", "{}").expect(200).string("$.data.secret");
    Instant now = Instant.now();
    owner
        .post("/api/v1/auth/2fa/enable", "{\"code\":\"" + Totp.code(secret, now) + "\"}")
        .expect(200);

    Response noCode = approveRaw(manager, "VOUCHER", 80_000, "Asha", null);
    assertThat(noCode.expect(422).string("$.reason")).isEqualTo("approver_code_required");
    Response wrongCode = approveRaw(manager, "VOUCHER", 80_000, "Asha", "000000");
    assertThat(wrongCode.expect(422).string("$.reason")).isEqualTo("invalid_code");
    approveRaw(manager, "VOUCHER", 80_000, "Asha", Totp.code(secret, now.plusSeconds(30)))
        .expect(201);
  }

  @Test
  @DisplayName(
      "QA-AUTH-7: asking a two-factor approver for the code is not a strike; approvals keep working")
  void missingApproverCodeIsNotAStrike() {
    Api owner = anonymous.as(adminToken);
    String secret = owner.post("/api/v1/auth/2fa/setup", "{}").expect(200).string("$.data.secret");
    java.util.List<String> recovery =
        owner
            .post(
                "/api/v1/auth/2fa/enable",
                "{\"code\":\"" + Totp.code(secret, Instant.now()) + "\"}")
            .expect(200)
            .json()
            .read("$.data.recoveryCodes");

    // As the web dialog does it: first without the code, then with it. Three times in a row (one
    // code each; a recovery code goes through the same second-factor check as a fresh TOTP code).
    for (int round = 0; round < 3; round++) {
      Response noCode = approveRaw(manager, "VOUCHER", 80_000, "Asha", null);
      assertThat(noCode.expect(422).string("$.reason")).isEqualTo("approver_code_required");
      approveRaw(manager, "VOUCHER", 80_000, "Asha", recovery.get(round)).expect(201);
    }
    // Five more code-less asks from one till: still not a lock on the till or on the manager.
    for (int i = 0; i < 5; i++) {
      assertThat(
              approveRaw(manager, "VOUCHER", 80_000, "Asha", null).expect(422).string("$.reason"))
          .isEqualTo("approver_code_required");
    }
    approveRaw(manager, "VOUCHER", 80_000, "Asha", recovery.get(3)).expect(201);
    Integer failures =
        new JdbcTemplate(dataSource)
            .queryForObject(
                "select failed_sign_ins from access.users where email = ?",
                Integer.class,
                adminEmail);
    assertThat(failures).isZero();
    // A wrong code still counts.
    assertThat(
            approveRaw(manager, "VOUCHER", 80_000, "Asha", "000000").expect(422).string("$.reason"))
        .isEqualTo("invalid_code");
  }

  @Test
  @DisplayName("QA-AUTH-3: the approval box stops a requester after three wrong passwords")
  void approvalGuessesAreLimited() {
    for (int i = 0; i < 3; i++) {
      Response wrong =
          manager.post(
              "/api/v1/approvals",
              "{\"action\":\"VOUCHER\",\"amount\":80000,\"reference\":\"Asha\",\"login\":\"%s\",\"password\":\"Guess#%d-2026-xyz\"}"
                  .formatted(adminEmail, i));
      assertThat(wrong.expect(422).string("$.reason")).isEqualTo("invalid_credentials");
    }
    // Even the right password: this screen must wait now.
    Response locked = approveRaw(manager, "VOUCHER", 80_000, "Asha", null);
    assertThat(locked.expect(423).string("$.reason")).isEqualTo("approval_attempts_locked");
    // The wrong tries counted on the manager's account as well (they used to be rolled back).
    Integer failures =
        new JdbcTemplate(dataSource)
            .queryForObject(
                "select failed_sign_ins from access.users where email = ?",
                Integer.class,
                adminEmail);
    assertThat(failures).isEqualTo(3);
  }

  // ------------------------------------------------------------------ sign-in and access

  @Test
  @DisplayName("QA-AUTH-4: wrong passwords from one address do not lock the account elsewhere")
  void lockIsPerClientAddress() {
    for (int i = 0; i < 5; i++) {
      Response wrong =
          anonymous.post(
              "/api/v1/auth/sign-in",
              "{\"email\":\"%s\",\"password\":\"Wrong#%d-2026-xyz\"}"
                  .formatted(cashierLogin.signIn(), i),
              "X-Real-IP",
              "41.59.10.10");
      assertThat(wrong.status()).isIn(401, 423);
    }
    Response attacker =
        anonymous.post(
            "/api/v1/auth/sign-in",
            "{\"email\":\"%s\",\"password\":\"%s\"}"
                .formatted(cashierLogin.signIn(), CASHIER_PASSWORD),
            "X-Real-IP",
            "41.59.10.10");
    assertThat(attacker.expect(423).string("$.reason")).isEqualTo("account_locked");
    // The cashier, at the branch's own connection, signs in.
    anonymous
        .post(
            "/api/v1/auth/sign-in",
            "{\"email\":\"%s\",\"password\":\"%s\"}"
                .formatted(cashierLogin.signIn(), CASHIER_PASSWORD),
            "X-Real-IP",
            "41.59.20.20")
        .expect(201);
  }

  @Test
  @DisplayName("QA-AUTH-5: cashiers do not see cost prices, batch costs or stock value")
  void cashiersDoNotSeeCost() throws IOException {
    String product = product("Amoxicillin 250mg", "OTC", 1_000, 400);
    receive(product, 10, 400, LocalDate.now(DAR).plusYears(2));

    // The owner sees them.
    assertThat(money(hq.get("/api/v1/products/" + product).expect(200), "$.data.costPrice"))
        .isEqualTo(400.0);
    assertThat(hq.get("/api/v1/stock?limit=5").expect(200).body()).contains("costValue");

    // The cashier gets the same answers without them.
    Response item = cashier.get("/api/v1/products/" + product).expect(200);
    assertThat(item.string("$.data.name")).isEqualTo("Amoxicillin 250mg");
    assertThat(item.body()).doesNotContain("costPrice");
    Response stock = cashier.get("/api/v1/stock?limit=5").expect(200);
    assertThat(stock.body()).contains("Amoxicillin 250mg").doesNotContain("costValue");
    assertThat(cashier.get("/api/v1/stock/" + product + "/batches").expect(200).body())
        .doesNotContain("unitCost");
    assertThat(cashier.get("/api/v1/stock/summary").expect(200).body()).doesNotContain("costValue");
    String sheet = cashier.get("/api/v1/products/export?format=csv").expect(200).body();
    assertThat(sheet).contains("Amoxicillin 250mg").doesNotContain("Cost");
    assertThat(cashier.get("/api/v1/stock/export?format=csv").expect(200).body())
        .doesNotContain("Cost value");

    // The built-in roles: every one but the Cashier holds it.
    Response roles = admin.get("/api/v1/roles").expect(200);
    for (String role : List.of("ADMIN", "BRANCH_MANAGER", "PHARMACIST", "STORE_KEEPER")) {
      List<List<String>> held =
          roles.json().read("$.data[?(@.code == '" + role + "')].permissions");
      assertThat(held.getFirst()).as(role).contains("inventory.cost");
    }
    List<List<String>> till = roles.json().read("$.data[?(@.code == 'CASHIER')].permissions");
    assertThat(till.getFirst()).doesNotContain("inventory.cost");
  }

  @Test
  @DisplayName("QA-AUTH-2: admin changes need a recent sign-in (step-up)")
  void adminChangesNeedARecentSignIn() {
    new JdbcTemplate(dataSource)
        .update(
            "update access.sessions set verified_at = now() - interval '1 hour'"
                + " where token_hash = encode(sha256(convert_to(?, 'UTF8')), 'hex')",
            adminToken);
    assertThat(
            admin
                .put("/api/v1/settings", "{\"receiptFooter\":\"Asante\"}")
                .expect(403)
                .string("$.reason"))
        .isEqualTo("reauthentication_required");
    assertThat(
            admin
                .post(
                    "/api/v1/webhooks",
                    "{\"url\":\"https://hooks.example.com/x\",\"events\":[\"sale.completed\"]}")
                .expect(403)
                .string("$.reason"))
        .isEqualTo("reauthentication_required");
    assertThat(admin.post("/api/v1/data-export", "{}").expect(403).string("$.reason"))
        .isEqualTo("reauthentication_required");
    // QA-AUTH-8 (#102): nor the M-Pesa or mobile-money account customers pay into.
    String collection =
        "{\"methodCode\":\"MPESA\",\"label\":\"M-Pesa\","
            + "\"accountReference\":\"QA-ATTACKER-TILL-999999\",\"enabled\":true}";
    assertThat(admin.put("/api/v1/payment-methods", collection).expect(403).string("$.reason"))
        .isEqualTo("reauthentication_required");
    assertThat(admin.get("/api/v1/payment-methods").expect(200).body())
        .doesNotContain("QA-ATTACKER-TILL-999999");
    // Reading is not a change.
    admin.get("/api/v1/settings").expect(200);
    anonymous
        .as(adminToken)
        .post("/api/v1/auth/confirm-identity", "{\"password\":\"" + ADMIN_PASSWORD + "\"}")
        .expect(200);
    admin.put("/api/v1/settings", "{\"receiptFooter\":\"Asante\"}").expect(200);
    assertThat(
            admin
                .put("/api/v1/payment-methods", collection)
                .expect(200)
                .string("$.data.accountReference"))
        .isEqualTo("QA-ATTACKER-TILL-999999");
  }

  // ------------------------------------------------------------------ sales and money

  @Test
  @DisplayName("QA-SALES-1: a fractional quantity is refused, not truncated")
  void fractionalQuantityIsRefused() {
    String product = product("Paracetamol 500mg", "OTC", 1_000, 400);
    receive(product, 10, 400, LocalDate.now(DAR).plusYears(2));
    Response half =
        cashier.post(
            "/api/v1/sales",
            """
            {"idempotencyKey":"%s","lines":[{"productUid":"%s","quantity":1.5}],
             "payments":[{"method":"CASH","amount":2000}]}
            """
                .formatted(UUID.randomUUID(), product));
    assertThat(half.status()).isEqualTo(400);
    assertThat(onHand(product)).isEqualTo(10);
  }

  @Test
  @DisplayName("QA-SALES-2: a payment with more decimals than TZS has is refused")
  void paymentPrecisionIsChecked() {
    String product = product("Zinc 20mg", "OTC", 1_000, 400);
    receive(product, 10, 400, LocalDate.now(DAR).plusYears(2));
    Response split =
        cashier.post(
            "/api/v1/sales",
            """
            {"idempotencyKey":"%s","lines":[{"productUid":"%s","quantity":1}],
             "payments":[{"method":"CASH","amount":0.005},
                         {"method":"MOBILE_MONEY","amount":999.995,"reference":"MP-1"}]}
            """
                .formatted(UUID.randomUUID(), product));
    assertThat(split.expect(422).string("$.reason")).isEqualTo("invalid_amount_precision");
    assertThat(onHand(product)).isEqualTo(10);
  }

  @Test
  @DisplayName("QA-FIN-2: voiding a voucher needs a reason and an approval, and is booked")
  void voucherVoidIsControlledAndBooked() {
    String voucher =
        manager
            .post("/api/v1/vouchers", "{\"value\":30000,\"paidBy\":\"CASH\"}")
            .expect(201)
            .string("$.data.uid");
    assertThat(
            manager
                .post("/api/v1/vouchers/" + voucher + "/void", "{}")
                .expect(422)
                .string("$.reason"))
        .isEqualTo("reason_required");
    String reason = "{\"reason\":\"Customer changed their mind\"}";
    Response refused = manager.post("/api/v1/vouchers/" + voucher + "/void", reason).expect(403);
    assertThat(refused.string("$.reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.action")).isEqualTo("VOUCHER_VOID");
    String token = approve(manager, "VOUCHER_VOID", 30_000, refused.string("$.reference"), null);
    manager.post("/api/v1/vouchers/" + voucher + "/void", reason, "X-Approval", token).expect(200);

    BigDecimal forfeited =
        eventuallyValue(
            () -> {
              BigDecimal credit =
                  scalar(
                      "select coalesce(sum(l.credit), 0) from finance.journal_lines l"
                          + " join finance.journal_entries e on e.id = l.entry_id"
                          + " where e.source_type = 'VOUCHER_VOID' and l.account_code = '4200'");
              return credit.signum() > 0 ? credit : null;
            });
    assertThat(forfeited).isEqualByComparingTo("30000");
    assertThat(
            scalar(
                "select coalesce(sum(l.debit), 0) from finance.journal_lines l"
                    + " join finance.journal_entries e on e.id = l.entry_id"
                    + " where e.source_type = 'VOUCHER_VOID' and l.account_code = '2300'"))
        .isEqualByComparingTo("30000");
  }

  @Test
  @DisplayName("QA-PRIV-1: the full export does not carry vouchers' spendable codes")
  void exportMasksVoucherCodes() throws IOException {
    manager
        .post("/api/v1/vouchers", "{\"code\":\"GIFTQR7K2Q99\",\"value\":10000,\"paidBy\":\"CASH\"}")
        .expect(201);
    Map<String, String> zip = unzip(admin.fullExport("/api/v1/data-export"));
    String vouchers = zip.get("sales/vouchers.csv");
    assertThat(vouchers).doesNotContain("GIFTQR7K2Q99").contains("••••2Q99");
  }

  @Test
  @DisplayName("QA-FIN-3: a VAT-registered pharmacy has a TIN and a VRN")
  void vatRegistrationNeedsTinAndVrn() {
    assertThat(
            admin
                .put("/api/v1/settings", "{\"vatRegistered\":true}")
                .expect(422)
                .string("$.reason"))
        .isIn("tin_required", "vrn_required");
    admin
        .put(
            "/api/v1/settings",
            "{\"vatRegistered\":true,\"tin\":\"123-456-789\",\"vrn\":\"40-012345-A\"}")
        .expect(200);
  }

  // ------------------------------------------------------------------ expiry

  @Test
  @DisplayName("owner's decision: a batch is not sold on its expiry date")
  void batchIsNotSoldOnItsExpiryDate() {
    String product = product("Cough syrup 100ml", "OTC", 5_000, 2_000);
    LocalDate today = LocalDate.now(DAR);
    // Stocking a batch that expires today is refused.
    Response stocked = receiveRaw(product, 5, 2_000, today);
    assertThat(stocked.expect(422).string("$.reason")).isEqualTo("batch_expired");
    receive(product, 5, 2_000, today.plusDays(1));
    // The day comes (moved here in the database): it may not be sold, and the till is told why.
    sqlInTenant(
        "update inventory.batches set expiry_date = ? where product_uid = ?::uuid",
        java.sql.Date.valueOf(today),
        product);
    Response sale = sellRaw(cashier, product, 1);
    assertThat(sale.expect(422).string("$.reason")).isEqualTo("stock_expired");
    assertThat(sale.string("$.detail")).contains("expiry date");
    // The stock shows it as expired.
    List<Boolean> expired =
        hq.get("/api/v1/stock/" + product + "/batches")
            .expect(200)
            .json()
            .read("$.data[*].expired");
    assertThat(expired).containsOnly(true);
  }

  // ------------------------------------------------------------------ API, files, headers

  @Test
  @DisplayName(
      "QA-API-1 and QA-OPS-5 (#85): 405 names the allowed methods; HTTPS answers carry HSTS, a"
          + " trusted proxy's X-Forwarded-Proto saying so")
  void allowHeaderAndHsts() {
    Response wrongMethod = admin.delete("/api/v1/settings");
    assertThat(wrongMethod.status()).isEqualTo(405);
    assertThat(wrongMethod.header("Allow")).contains("GET").contains("PUT");
    // The test's connection is from loopback, a trusted proxy by default (Railway's "private").
    assertThat(
            admin
                .get("/api/v1/settings", "X-Forwarded-Proto", "https")
                .header("Strict-Transport-Security"))
        .isEqualTo("max-age=31536000; includeSubDomains");
    assertThat(
            anonymous
                .get("/api/v1/auth/me", "X-Forwarded-Proto", "https")
                .header("Strict-Transport-Security"))
        .contains("max-age=31536000")
        .contains("includeSubDomains");
    // Plain HTTP: none (a browser would ignore it there anyway, RFC 6797 §8.1).
    assertThat(admin.get("/api/v1/settings").header("Strict-Transport-Security")).isNull();
    assertThat(
            admin
                .get("/api/v1/settings", "X-Forwarded-Proto", "http")
                .header("Strict-Transport-Security"))
        .isNull();
  }

  @Test
  @DisplayName("QA-FILES-1 and QA-FILES-2: the wrong bytes are 415, an overflowing amount 422")
  void uploadsAreChecked() {
    String path = "/api/v1/files?ownerType=TENANT&ownerUid=" + tenant;
    byte[] html =
        "<html><script>alert(1)</script></html>".repeat(4).getBytes(StandardCharsets.UTF_8);
    Response disguised = admin.upload(path, "evil.png", "image/png", html);
    assertThat(disguised.expect(415).string("$.reason")).isEqualTo("content_mismatch");
    assertThat(admin.upload(path, "poly.pdf", "application/pdf", html).expect(415).status())
        .isEqualTo(415);
    byte[] pdf = "%PDF-1.4\n1 0 obj << >> endobj\ntrailer << >>\n%%EOF\n".getBytes();
    admin.upload(path, "licence.pdf", "application/pdf", pdf).expect(201);

    Response overflow =
        manager.post(
            "/api/v1/approvals",
            "{\"action\":\"VOUCHER\",\"amount\":1e20,\"reference\":\"Asha\",\"login\":\"%s\",\"password\":\"%s\"}"
                .formatted(adminEmail, ADMIN_PASSWORD));
    assertThat(overflow.expect(422).string("$.reason")).isEqualTo("value_out_of_range");
  }

  // ------------------------------------------------------------------ platform

  @Test
  @DisplayName("QA-PLAT-1: root actions on a pharmacy are in both audit trails; reads are not")
  void rootActionsAreAudited() {
    root.post(
            "/api/v1/platform/tenants/" + tenant + "/suspend",
            "{\"kind\":\"OTHER\",\"reason\":\"SEED regression check\"}")
        .expect(200);
    root.post("/api/v1/platform/tenants/" + tenant + "/reactivate", "{}").expect(200);

    Response platform =
        root.get("/api/v1/platform/audit?action=TENANT_SUSPENDED&entityUid=" + tenant).expect(200);
    assertThat(platform.read("$.data.items.length()", Integer.class)).isEqualTo(1);
    assertThat(platform.body()).contains("SEED regression check").contains("OTHER");
    Response own =
        admin.get("/api/v1/audit?action=TENANT_SUSPENDED&entityUid=" + tenant).expect(200);
    assertThat(own.read("$.data.items.length()", Integer.class)).isEqualTo(1);
    // The root administrator's note stays in the platform's trail.
    assertThat(own.body()).contains("OTHER").doesNotContain("SEED regression check");
    assertThat(
            admin
                .get("/api/v1/audit?action=TENANT_REACTIVATED&entityUid=" + tenant)
                .expect(200)
                .read("$.data.items.length()", Integer.class))
        .isEqualTo(1);

    // The root console's reads and heartbeats are not root actions.
    root.get("/api/v1/platform/tenants?limit=1").expect(200);
    root.post("/api/v1/auth/activity", "{}");
    String noted =
        root.get("/api/v1/platform/audit?action=ROOT_REQUEST&limit=100").expect(200).body();
    assertThat(noted)
        .doesNotContain("\"GET /api/v1/platform/tenants\"")
        .doesNotContain("/api/v1/auth/activity");
  }

  @Test
  @DisplayName("QA-PERF-2: the root console's export is a background job with a link")
  void rootExportIsABackgroundJob() throws IOException {
    String tenants = "/api/v1/platform/tenants/" + tenant;
    root.get(tenants + "/export").expect(405);
    Response started = root.post(tenants + "/export", "{}").expect(202);
    assertThat(started.string("$.data.status")).isIn("PENDING", "RUNNING");
    String job = started.string("$.data.uid");
    String link =
        eventuallyValue(
            () -> {
              Response status = root.get(tenants + "/export/" + job).expect(200);
              return "READY".equals(status.string("$.data.status"))
                  ? status.string("$.data.downloadUrl")
                  : null;
            });
    assertThat(unzip(api().download(link))).containsKey("manifest.json");
  }

  @Test
  @DisplayName("QA-PERF-3: a sale writes a handful of audit rows, not one per row it touches")
  void aSaleWritesFewAuditRows() {
    String product = product("Ibuprofen 400mg", "OTC", 1_000, 400);
    receive(product, 50, 400, LocalDate.now(DAR).plusYears(2));
    sellRaw(cashier, product, 1).expect(201);
    // The first sale's entry is posted after it commits: counted before the five are made.
    eventually(
        () ->
            scalar("select count(*) from finance.journal_entries where source_type = 'SALE'")
                    .intValue()
                >= 1);
    long before = scalar("select count(*) from audit.entries").longValue();
    String product2 = product;
    for (int i = 0; i < 5; i++) {
      sellRaw(cashier, product2, 1).expect(201);
    }
    // Let the books and read models catch up before counting.
    eventually(
        () ->
            scalar("select count(*) from finance.journal_entries where source_type = 'SALE'")
                    .intValue()
                >= 6);
    try {
      Thread.sleep(1500);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    long after = scalar("select count(*) from audit.entries").longValue();
    Map<String, Object> byType = new HashMap<>();
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              JdbcTemplate jdbc = scoped();
              jdbc.query(
                  "select action || ' ' || coalesce(entity_type, '-') as k, count(*) as n"
                      + " from audit.entries group by 1 order by 2 desc",
                  rs -> {
                    byType.put(rs.getString("k"), rs.getLong("n"));
                  });
            });
    double perSale = (after - before) / 5.0;
    System.out.println("QA-PERF-3 audit rows per sale: " + perSale + " " + byType);
    // The sale and its journal entry; not the stock level it moved (its Movement is the record).
    assertThat(perSale).as("audit rows per sale: " + byType).isLessThanOrEqualTo(2.0);
  }

  // ------------------------------------------------------------------ helpers

  private Response approveRaw(Api at, String action, long amount, String reference, String code) {
    return at.post(
        "/api/v1/approvals",
        "{\"action\":\"%s\",\"amount\":%d,%s\"login\":\"%s\",\"password\":\"%s\"%s}"
            .formatted(
                action,
                amount,
                reference == null ? "" : "\"reference\":\"" + reference + "\",",
                adminEmail,
                ADMIN_PASSWORD,
                code == null ? "" : ",\"code\":\"" + code + "\""));
  }

  private String approve(Api at, String action, long amount, String reference, String code) {
    return approveRaw(at, action, amount, reference, code).expect(201).string("$.data.token");
  }

  private String product(String name, String schedule, int price, int cost) {
    return admin
        .post(
            "/api/v1/products",
            """
            {"name":"%s","genericName":"%s","dosageForm":"TABLET","schedule":"%s",
             "sellingPrice":%d,"costPrice":%d,"taxRatePercent":0}
            """
                .formatted(name, name, schedule, price, cost))
        .expect(201)
        .string("$.data.uid");
  }

  private void receive(String product, int quantity, int cost, LocalDate expiry) {
    receiveRaw(product, quantity, cost, expiry).expect(201);
  }

  private Response receiveRaw(String product, int quantity, int cost, LocalDate expiry) {
    return hq.post(
        "/api/v1/goods-receipts",
        """
        {"supplierUid":"%s","supplierInvoiceNumber":"%s","lines":[
          {"productUid":"%s","batchNumber":"%s","expiryDate":"%s","quantity":%d,"unitCost":%d}]}
        """
            .formatted(
                supplier,
                "INV-" + UUID.randomUUID().toString().substring(0, 8),
                product,
                "B-" + UUID.randomUUID().toString().substring(0, 6),
                expiry,
                quantity,
                cost));
  }

  private static Response sellRaw(Api at, String product, int quantity) {
    return at.post(
        "/api/v1/sales",
        """
        {"idempotencyKey":"%s","lines":[{"productUid":"%s","quantity":%d}],
         "payments":[{"method":"CASH","amount":200000}]}
        """
            .formatted(UUID.randomUUID(), product, quantity));
  }

  private int onHand(String product) {
    List<Object> quantities =
        hq.get("/api/v1/stock/" + product + "/batches")
            .expect(200)
            .json()
            .read("$.data[*].quantity");
    return quantities.stream().mapToInt(q -> ((Number) q).intValue()).sum();
  }

  private JdbcTemplate scoped() {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    jdbc.queryForObject("select set_config('pharmacy.tenant_uid', ?, true)", String.class, tenant);
    return jdbc;
  }

  private BigDecimal scalar(String sql) {
    return new TransactionTemplate(transactions)
        .execute(status -> scoped().queryForObject(sql, BigDecimal.class));
  }

  private void sqlInTenant(String sql, Object... args) {
    new TransactionTemplate(transactions)
        .executeWithoutResult(status -> assertThat(scoped().update(sql, args)).isPositive());
  }

  private static double money(Response response, String path) {
    Object value = response.json().read(path);
    return value instanceof Number number
        ? number.doubleValue()
        : Double.parseDouble((String) value);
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

  @SuppressWarnings("unused")
  private static boolean missing(Response response, String path) {
    try {
      response.json().read(path);
      return false;
    } catch (PathNotFoundException absent) {
      return true;
    }
  }
}
