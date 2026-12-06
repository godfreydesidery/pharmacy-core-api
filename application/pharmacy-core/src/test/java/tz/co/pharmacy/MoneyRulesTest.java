package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;
import static tz.co.pharmacy.support.Api.eventually;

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
 * The owner's money decisions of 6 Dec 2026 and the money defects fixed with them: sales debit
 * notes need a manager above the approval limit, fit the customer's credit limit and are refused on
 * a returned sale (QA-FIN-8, api#116); a VAT rate is 0 to 25% (owner); a customer's payment names
 * its method and pays no more than is owed unless it is a deposit, which above the limit needs a
 * manager (QA-FIN-9, api#120); supplier debit notes take no VAT above 25% of the net and one
 * supplier reference once (QA-FIN-5, api#103); debit-note amounts with too many decimals are
 * refused (QA-FIN-6, api#108); an exchange rate far from the last one needs a manager (QA-FX-1,
 * api#104); a sale's idempotency key answers only its own cashier at its own branch (QA-SALES-4,
 * api#107).
 */
class MoneyRulesTest extends IntegrationTest {

  private static final String ADMIN_PASSWORD = "Mnazi#2026x-strong";
  private static final String STAFF_PASSWORD = "Mtende#2026x-strong";

  private Api anonymous;
  private Api admin;
  private Api hqAdmin;
  private Api secondAdmin;
  private Api manager;
  private Api cashier;
  private Api otherCashier;
  private String tenant;
  private String adminEmail;
  private String product;
  private String supplier;
  private String receipt;

  @BeforeEach
  void pharmacy() {
    anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "MR" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    adminEmail = code.toLowerCase() + "@test.local";
    tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Money %s","legalName":"Money %s Ltd","country":"TZ",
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
    hqAdmin = admin.in(tenant, hq);
    secondAdmin = admin.in(tenant, second);
    manager = member("Juma Manager", "BRANCH_MANAGER", hq);
    cashier = member("Till Cashier", "CASHIER", hq);
    otherCashier = member("Second Cashier", "CASHIER", second);

    supplier =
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
    for (Api at : List.of(hqAdmin, secondAdmin)) {
      String uid =
          at.post(
                  "/api/v1/goods-receipts",
                  """
                  {"supplierUid":"%s","supplierInvoiceNumber":"%s","lines":[
                    {"productUid":"%s","batchNumber":"B-1","expiryDate":"%s","quantity":50,
                     "unitCost":400}]}
                  """
                      .formatted(
                          supplier,
                          "INV-" + UUID.randomUUID().toString().substring(0, 8),
                          product,
                          LocalDate.now().plusYears(2)))
              .expect(201)
              .string("$.data.uid");
      if (receipt == null) {
        receipt = uid;
      }
    }
  }

  // ------------------------------------------------------------------ sales debit notes

  @Test
  @DisplayName("QA-FIN-8: a debit note above the approval limit needs a manager (DEBIT_NOTE)")
  void debitNoteAboveTheLimitNeedsApproval() {
    String customer = customer("Asha Juma", 1_000_000);
    Response sold = sell(cashier, customer, 1, "{\"method\":\"CASH\",\"amount\":1000}");
    String sale = sold.string("$.data.uid");
    String number = sold.string("$.data.number");

    // Below the limit (100 + 18% VAT): no approval.
    manager
        .post("/api/v1/sales/" + sale + "/debit-notes", "{\"netAmount\":100,\"reason\":\"Low\"}")
        .expect(201);

    // 60,000 + 18% = 70,800, above the default limit of 50,000.
    String body = "{\"netAmount\":60000,\"reason\":\"Under-billed\"}";
    Response asked = manager.post("/api/v1/sales/" + sale + "/debit-notes", body).expect(403);
    assertThat(asked.string("$.reason")).isEqualTo("approval_required");
    assertThat(asked.string("$.action")).isEqualTo("DEBIT_NOTE");
    assertThat(asked.read("$.amount", Double.class)).isEqualTo(70_800.0);
    // The reference names the sale and the amount.
    assertThat(asked.string("$.reference")).isEqualTo("Debit note on " + number + ", 70800.00");
    String token = approve("DEBIT_NOTE", 70_800, asked.string("$.reference"));
    Response issued =
        manager
            .post("/api/v1/sales/" + sale + "/debit-notes", body, "X-Approval", token)
            .expect(201);
    assertThat(issued.read("$.data.total", Double.class)).isEqualTo(70_800.0);
    // The approval was used up.
    manager.post("/api/v1/sales/" + sale + "/debit-notes", body, "X-Approval", token).expect(403);
  }

  @Test
  @DisplayName("QA-FIN-8: a debit note must fit the customer's credit limit")
  void debitNoteRespectsTheCreditLimit() {
    String customer = customer("Rehema Ali", 1_000);
    String sale =
        sell(cashier, customer, 1, "{\"method\":\"CASH\",\"amount\":1000}").string("$.data.uid");

    Response over =
        manager
            .post(
                "/api/v1/sales/" + sale + "/debit-notes",
                "{\"netAmount\":5000,\"reason\":\"Under-billed\"}")
            .expect(422);
    assertThat(over.string("$.reason")).isEqualTo("credit_limit_exceeded");
    assertThat(over.string("$.field")).isEqualTo("netAmount");
    assertThat(over.read("$.limit", Double.class)).isEqualTo(1_000.0);
    // Nothing was charged.
    assertThat(balance(customer)).isZero();

    // 500 + 90 VAT fits under 1,000.
    manager
        .post(
            "/api/v1/sales/" + sale + "/debit-notes",
            "{\"netAmount\":500,\"reason\":\"Under-billed\"}")
        .expect(201);
    assertThat(balance(customer)).isEqualTo(590.0);
  }

  @Test
  @DisplayName("QA-FIN-8: a sale returned in full takes no debit note")
  void noDebitNoteOnAReturnedSale() {
    String customer = customer("Baraka Said", 100_000);
    Response sold = sell(cashier, customer, 2, "{\"method\":\"CASH\",\"amount\":2000}");
    String sale = sold.string("$.data.uid");
    hqAdmin
        .post(
            "/api/v1/sales/" + sale + "/returns",
            """
            {"reason":"Changed mind","lines":[{"saleLineUid":"%s","quantity":1}]}
            """
                .formatted(sold.string("$.data.lines[0].uid")))
        .expect(201);
    // Partly returned: a note is still allowed.
    manager
        .post("/api/v1/sales/" + sale + "/debit-notes", "{\"netAmount\":10,\"reason\":\"Fee\"}")
        .expect(201);
    hqAdmin
        .post(
            "/api/v1/sales/" + sale + "/returns",
            """
            {"reason":"Changed mind","lines":[{"saleLineUid":"%s","quantity":1}]}
            """
                .formatted(sold.string("$.data.lines[0].uid")))
        .expect(201);

    Response refused =
        manager
            .post(
                "/api/v1/sales/" + sale + "/debit-notes", "{\"netAmount\":100,\"reason\":\"Fee\"}")
            .expect(422);
    assertThat(refused.string("$.reason")).isEqualTo("debit_note_on_returned_sale");
    assertThat(refused.string("$.field")).isEqualTo("saleUid");
  }

  @Test
  @DisplayName("QA-FIN-6: debit-note amounts with more decimals than TZS has are refused")
  void debitNoteAmountsKeepTheirPrecision() {
    String customer = customer("Zawadi Mrema", 100_000);
    String sale =
        sell(cashier, customer, 1, "{\"method\":\"CASH\",\"amount\":1000}").string("$.data.uid");
    Response sales =
        manager
            .post(
                "/api/v1/sales/" + sale + "/debit-notes",
                "{\"netAmount\":100.005,\"reason\":\"QA\"}")
            .expect(422);
    assertThat(sales.string("$.reason")).isEqualTo("invalid_amount_precision");
    assertThat(sales.string("$.field")).isEqualTo("netAmount");

    Response net =
        admin
            .post(
                "/api/v1/goods-receipts/" + receipt + "/debit-notes",
                "{\"netAmount\":100.005,\"vatAmount\":18,\"reason\":\"QA\"}")
            .expect(422);
    assertThat(net.string("$.reason")).isEqualTo("invalid_amount_precision");
    assertThat(net.string("$.field")).isEqualTo("netAmount");
    Response vat =
        admin
            .post(
                "/api/v1/goods-receipts/" + receipt + "/debit-notes",
                "{\"netAmount\":100,\"vatAmount\":18.005,\"reason\":\"QA\"}")
            .expect(422);
    assertThat(vat.string("$.reason")).isEqualTo("invalid_amount_precision");
    assertThat(vat.string("$.field")).isEqualTo("vatAmount");
    // Trailing zeros are not decimals.
    admin
        .post(
            "/api/v1/goods-receipts/" + receipt + "/debit-notes",
            "{\"netAmount\":100.500,\"vatAmount\":18.00,\"reason\":\"QA\",\"supplierReference\":\"SDN-1\"}")
        .expect(201);
  }

  // ------------------------------------------------------------------ VAT rate

  @Test
  @DisplayName("owner: the standard VAT rate and a product's rate are 0 to 25%")
  void vatRateIsCapped() {
    for (String rate : List.of("25.01", "26", "180", "-1")) {
      Response refused =
          admin.put("/api/v1/settings", "{\"defaultTaxRatePercent\":%s}".formatted(rate));
      assertThat(refused.expect(422).string("$.reason")).as(rate).isEqualTo("invalid_vat_rate");
      assertThat(refused.string("$.field")).isEqualTo("defaultTaxRatePercent");
      assertThat(refused.read("$.max", Double.class)).isEqualTo(25.0);
    }
    admin.put("/api/v1/settings", "{\"defaultTaxRatePercent\":25}").expect(200);
    admin.put("/api/v1/settings", "{\"defaultTaxRatePercent\":0}").expect(200);
    admin.put("/api/v1/settings", "{\"defaultTaxRatePercent\":18}").expect(200);

    Response product =
        admin.post(
            "/api/v1/products",
            """
            {"name":"Hand Cream","dosageForm":"LOTION","schedule":"OTC","productType":"COSMETIC",
             "trackingMode":"BATCH","sellingPrice":2000,"costPrice":900,"taxRatePercent":30}
            """);
    assertThat(product.expect(422).string("$.reason")).isEqualTo("invalid_vat_rate");
    assertThat(product.string("$.field")).isEqualTo("taxRatePercent");
  }

  // ------------------------------------------------------------------ customer payments

  @Test
  @DisplayName(
      "owner: a payment above what is owed is refused unless it is a deposit; a large deposit"
          + " needs a manager; both book Cr 1100")
  void overpaymentNeedsADeposit() {
    String customer = customer("Clinic Upendo", 100_000);
    // Owing nothing: any payment is more than is owed.
    Response nothingOwed = pay(manager, customer, 1_000, "CASH", null).expect(422);
    assertThat(nothingOwed.string("$.reason")).isEqualTo("payment_exceeds_balance");
    assertThat(nothingOwed.string("$.field")).isEqualTo("amount");
    assertThat(nothingOwed.read("$.balance", Double.class)).isZero();

    // 3,000 on account, then 2,000 paid: 1,000 left.
    sell(hqAdmin, customer, 3, "{\"method\":\"CREDIT\",\"amount\":3000}");
    pay(manager, customer, 2_000, "MOBILE_MONEY", null).expect(201);
    Response over = pay(manager, customer, 2_000, "CASH", null).expect(422);
    assertThat(over.string("$.reason")).isEqualTo("payment_exceeds_balance");
    assertThat(over.read("$.balance", Double.class)).isEqualTo(1_000.0);
    assertThat(over.read("$.excess", Double.class)).isEqualTo(1_000.0);
    assertThat(balance(customer)).isEqualTo(1_000.0);

    // As a deposit: the debt is settled and 1,000 stays as account credit.
    pay(manager, customer, 2_000, "CASH", true).expect(201);
    assertThat(balance(customer)).isEqualTo(-1_000.0);

    // A deposit above the approval limit (the excess, 60,000) needs a manager.
    Response asked = pay(manager, customer, 60_000, "BANK_TRANSFER", true).expect(403);
    assertThat(asked.string("$.reason")).isEqualTo("approval_required");
    assertThat(asked.string("$.action")).isEqualTo("CUSTOMER_DEPOSIT");
    assertThat(asked.read("$.amount", Double.class)).isEqualTo(60_000.0);
    assertThat(asked.string("$.reference")).isEqualTo("Deposit for Clinic Upendo");
    String token = approve("CUSTOMER_DEPOSIT", 60_000, asked.string("$.reference"));
    manager
        .post(
            "/api/v1/receivables/payments",
            payment(customer, 60_000, "BANK_TRANSFER", true),
            "X-Approval",
            token)
        .expect(201);
    assertThat(balance(customer)).isEqualTo(-61_000.0);

    // No method named: refused, never booked as cash.
    Response unnamed = pay(manager, customer, 100, null, true).expect(422);
    assertThat(unnamed.string("$.reason")).isEqualTo("payment_method_required");
    assertThat(unnamed.string("$.field")).isEqualTo("method");

    // Every payment, deposits included, is Cr 1100: GL 1100 equals the account.
    eventually(() -> ledger("1100") == -61_000.0);
  }

  // ------------------------------------------------------------------ supplier debit notes

  @Test
  @DisplayName(
      "QA-FIN-5: a supplier debit note takes no VAT above 25% of the net, and one reference once")
  void supplierDebitNoteVatAndReference() {
    String path = "/api/v1/goods-receipts/" + receipt + "/debit-notes";
    Response vat =
        admin.post(path, "{\"netAmount\":100,\"vatAmount\":500,\"reason\":\"QA\"}").expect(422);
    assertThat(vat.string("$.reason")).isEqualTo("invalid_vat_amount");
    assertThat(vat.string("$.field")).isEqualTo("vatAmount");
    assertThat(vat.read("$.max", Double.class)).isEqualTo(25.0);
    admin.post(path, "{\"netAmount\":100,\"vatAmount\":25.01,\"reason\":\"QA\"}").expect(422);
    admin
        .post(
            path,
            "{\"netAmount\":100,\"vatAmount\":25,\"reason\":\"QA\",\"supplierReference\":\"SDN-3\"}")
        .expect(201);

    String first =
        admin
            .post(
                path,
                "{\"netAmount\":1000,\"vatAmount\":180,\"reason\":\"QA\",\"supplierReference\":\"SDN-4\"}")
            .expect(201)
            .string("$.data.number");
    Response again =
        admin
            .post(
                path,
                "{\"netAmount\":1000,\"vatAmount\":180,\"reason\":\"QA\",\"supplierReference\":\"sdn-4\"}")
            .expect(422);
    assertThat(again.string("$.reason")).isEqualTo("duplicate_debit_note");
    assertThat(again.string("$.field")).isEqualTo("supplierReference");
    assertThat(again.string("$.number")).isEqualTo(first);
    // Another supplier document: another reference.
    admin
        .post(
            path,
            "{\"netAmount\":10,\"vatAmount\":1.8,\"reason\":\"QA\",\"supplierReference\":\"SDN-5\"}")
        .expect(201);

    // The owner's decision of 6 Dec 2026: the supplier's reference is required.
    for (String missing :
        List.of(
            "{\"netAmount\":10,\"vatAmount\":1.8,\"reason\":\"QA\"}",
            "{\"netAmount\":10,\"vatAmount\":1.8,\"reason\":\"QA\",\"supplierReference\":null}",
            "{\"netAmount\":10,\"vatAmount\":1.8,\"reason\":\"QA\",\"supplierReference\":\"  \"}")) {
      Response refused = admin.post(path, missing).expect(422);
      assertThat(refused.string("$.reason")).as(missing).isEqualTo("supplier_reference_required");
      assertThat(refused.string("$.field")).isEqualTo("supplierReference");
    }
    List<Object> notes = admin.get(path).expect(200).json().read("$.data[*].supplierReference");
    assertThat(notes).hasSize(3).doesNotContainNull();
  }

  // ------------------------------------------------------------------ exchange rates

  @Test
  @DisplayName(
      "QA-FX-1: a rate more than 20% from the last one needs a manager; refused, it is not used")
  void rateJumpNeedsApproval() {
    String rate = "{\"base\":\"USD\",\"quote\":\"TZS\",\"rate\":%s,\"effectiveOn\":\"%s\"}";
    LocalDate today = LocalDate.now();
    manager.post("/api/v1/fx/rates", rate.formatted(2500, today)).expect(201);
    // 16% up: allowed.
    manager.post("/api/v1/fx/rates", rate.formatted(2900, today)).expect(201);

    Response asked = manager.post("/api/v1/fx/rates", rate.formatted(1_000_000, today));
    assertThat(asked.expect(403).string("$.reason")).isEqualTo("approval_required");
    assertThat(asked.string("$.action")).isEqualTo("FX_RATE_JUMP");
    assertThat(asked.string("$.reference")).isEqualTo("USD/TZS 1000000");
    assertThat(asked.read("$.previousRate", Double.class)).isEqualTo(2900.0);
    assertThat(asked.read("$.changePercent", Double.class)).isGreaterThan(20.0);
    assertThat(asked.read("$.maxChangePercent", Double.class)).isEqualTo(20.0);
    // The till keeps the last rate.
    assertThat(latestUsd()).isEqualTo(2900.0);

    // A drop is a jump too.
    manager.post("/api/v1/fx/rates", rate.formatted(2000, today)).expect(403);

    String token =
        approve("FX_RATE_JUMP", asked.read("$.amount", Double.class), asked.string("$.reference"));
    manager
        .post("/api/v1/fx/rates", rate.formatted(1_000_000, today), "X-Approval", token)
        .expect(201);
    assertThat(latestUsd()).isEqualTo(1_000_000.0);
    assertThat(admin.get("/api/v1/audit?action=EXCHANGE_RATE_JUMP&limit=10").expect(200).body())
        .contains("2900")
        .contains("1000000");
  }

  // ------------------------------------------------------------------ idempotency keys

  @Test
  @DisplayName(
      "QA-SALES-4: a sale's key replayed by another cashier or branch gets no one else's sale")
  void saleKeyIsTheCashiers() {
    String key = UUID.randomUUID().toString();
    String body =
        """
        {"idempotencyKey":"%s","lines":[{"productUid":"%s","quantity":1}],
         "payments":[{"method":"CASH","amount":1000}]}
        """
            .formatted(key, product);
    Response first = cashier.post("/api/v1/sales", body).expect(201);
    String number = first.string("$.data.number");

    for (Api other : List.of(otherCashier, manager, secondAdmin)) {
      Response refused = other.post("/api/v1/sales", body).expect(422);
      assertThat(refused.string("$.reason")).isEqualTo("idempotency_key_reused");
      assertThat(refused.body()).doesNotContain(number).doesNotContain(first.string("$.data.uid"));
    }
    // The cashier who made it still gets it back.
    Response again = cashier.post("/api/v1/sales", body).expect(201);
    assertThat(again.string("$.data.uid")).isEqualTo(first.string("$.data.uid"));
  }

  @Test
  @DisplayName("QA-SALES-4: an Idempotency-Key replayed at another branch is not answered")
  void requestKeyIsTheBranchs() {
    String key = UUID.randomUUID().toString();
    String body = "{\"value\":1000,\"paidBy\":\"CASH\"}";
    Response first = hqAdmin.post("/api/v1/vouchers", body, "Idempotency-Key", key).expect(201);
    Response other = secondAdmin.post("/api/v1/vouchers", body, "Idempotency-Key", key);
    assertThat(other.expect(422).string("$.reason")).isEqualTo("idempotency_key_reused");
    assertThat(other.body()).doesNotContain(first.string("$.data.code"));
    Response replay = hqAdmin.post("/api/v1/vouchers", body, "Idempotency-Key", key).expect(201);
    assertThat(replay.string("$.data.uid")).isEqualTo(first.string("$.data.uid"));
  }

  // ------------------------------------------------------------------ helpers

  private Api member(String name, String role, String branch) {
    Staff.Login login = Staff.login(admin, anonymous, name, role, STAFF_PASSWORD, branch);
    return anonymous.as(anonymous.signIn(login.signIn(), STAFF_PASSWORD)).in(tenant, branch);
  }

  private String customer(String name, int creditLimit) {
    return admin
        .post(
            "/api/v1/customers",
            "{\"name\":\"%s\",\"creditLimit\":%d}".formatted(name, creditLimit))
        .expect(201)
        .string("$.data.uid");
  }

  private Response sell(Api at, String customer, int quantity, String payment) {
    return at.post(
            "/api/v1/sales",
            """
            {"idempotencyKey":"%s",%s"lines":[{"productUid":"%s","quantity":%d}],
             "payments":[%s]}
            """
                .formatted(
                    UUID.randomUUID(),
                    customer == null ? "" : "\"customerUid\":\"" + customer + "\",",
                    product,
                    quantity,
                    payment))
        .expect(201);
  }

  private static String payment(String customer, double amount, String method, Boolean deposit) {
    return "{\"customerUid\":\"%s\",\"amount\":%s,\"currency\":\"TZS\"%s%s}"
        .formatted(
            customer,
            amount,
            method == null ? "" : ",\"method\":\"" + method + "\"",
            deposit == null ? "" : ",\"deposit\":" + deposit);
  }

  private Response pay(Api at, String customer, double amount, String method, Boolean deposit) {
    return at.post("/api/v1/receivables/payments", payment(customer, amount, method, deposit));
  }

  private double balance(String customer) {
    return admin
        .get("/api/v1/receivables/accounts/" + customer)
        .expect(200)
        .read("$.data.balance", Double.class);
  }

  private double latestUsd() {
    return admin
        .get("/api/v1/fx/rates/latest?base=USD&quote=TZS")
        .expect(200)
        .read("$.data.rate", Double.class);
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

  /** The owner approves, on the manager's screen, what the manager was refused. */
  private String approve(String action, double amount, String reference) {
    return manager
        .post(
            "/api/v1/approvals",
            "{\"action\":\"%s\",\"amount\":%s,\"reference\":\"%s\",\"login\":\"%s\",\"password\":\"%s\"}"
                .formatted(action, amount, reference, adminEmail, ADMIN_PASSWORD))
        .expect(201)
        .string("$.data.token");
  }
}
