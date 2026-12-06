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

/**
 * The owner's decision of 6 Dec 2026 on api#144 (QA-SALES-6): a cash refund is paid from a drawer
 * that holds it. One above the drawer's expected cash is refused (422 refund_exceeds_drawer, with
 * what the drawer holds), and the cashier pays the cash share by mobile money, a new voucher or the
 * customer's account instead ({@code cashRefundMethod}). The drawer then still closes with a true
 * count. One product at TZS 10,000 keeps the arithmetic readable; refunds stay below the approval
 * limit (50,000).
 */
class DrawerRefundTest extends IntegrationTest {

  private static final double PRICE = 10_000.0;

  private Api admin;
  private Api till;
  private String adminEmail;
  private String product;
  private String clinic;

  @BeforeEach
  void pharmacy() {
    Api anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "DR" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    String email = code.toLowerCase() + "@test.local";
    adminEmail = email;
    String tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Drawer %s","legalName":"Drawer %s Ltd","country":"TZ",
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
    admin.put("/api/v1/settings", "{\"acceptedCurrencies\":[\"TZS\",\"USD\"]}").expect(200);
    admin
        .post(
            "/api/v1/fx/rates",
            "{\"base\":\"USD\",\"quote\":\"TZS\",\"rate\":2500,\"effectiveOn\":\"%s\"}"
                .formatted(LocalDate.now()))
        .expect(201);
    product =
        admin
            .post(
                "/api/v1/products",
                """
                {"name":"Amoxicillin 500mg","genericName":"Amoxicillin","dosageForm":"CAPSULE",
                 "schedule":"OTC","sellingPrice":%s,"costPrice":6000,"taxRatePercent":0,
                 "storage":"ROOM_TEMPERATURE"}
                """
                    .formatted(PRICE))
            .expect(201)
            .string("$.data.uid");
    till.post(
            "/api/v1/stock/opening",
            """
            {"productUid":"%s","batchNumber":"AMX-1","expiryDate":"%s","quantity":200,"unitCost":6000}
            """
                .formatted(product, LocalDate.now().plusYears(2)))
        .expect(201);
    clinic =
        admin
            .post(
                "/api/v1/customers",
                """
                {"name":"City Clinic","phone":"+255700000001","type":"WHOLESALE",
                 "creditLimit":50000,"paymentTerms":"NET_30"}
                """)
            .expect(201)
            .string("$.data.uid");
  }

  @Test
  @DisplayName(
      "api#144: a cash refund above the drawer's cash is refused with what it holds; paid by mobile"
          + " money or a voucher instead, and the drawer closes with a true count")
  void refundAboveTheDrawerIsRefused() {
    // Sold before the shift opened: the cash is in no drawer.
    Response sale = sell(null, 2, payment("CASH", 2 * PRICE, null)).expect(201);
    String line = sale.string("$.data.lines[0].uid");
    till.post("/api/v1/shifts/open", "{\"openingFloat\":5000}").expect(201);

    Response refused = till.post(returns(sale), returnBody(line, null)).expect(422);
    assertThat(refused.string("$.reason")).isEqualTo("refund_exceeds_drawer");
    assertThat(refused.string("$.field")).isEqualTo("cashRefundMethod");
    assertThat(money(refused, "$.available")).isEqualTo(5_000.0);
    assertThat(money(refused, "$.cashRefund")).isEqualTo(PRICE);
    assertThat(refused.json().read("$.alternatives", List.class))
        .containsExactly("MOBILE_MONEY", "VOUCHER");
    assertThat(refused.string("$.detail"))
        .contains("Refund by mobile money or a voucher instead.")
        .doesNotContain("account");
    // Nothing was recorded: no units back, no cash out of the drawer.
    Response unchanged = till.get("/api/v1/sales/" + sale.string("$.data.uid")).expect(200);
    assertThat(unchanged.read("$.data.lines[0].returnedQuantity", Integer.class)).isZero();
    Response drawer = till.get("/api/v1/shifts/current").expect(200);
    assertThat(money(drawer, "$.data.expectedCash")).isEqualTo(5_000.0);

    // api#154: by mobile money, it names where the money went (a number or an M-Pesa code).
    Response unnamed =
        till.post(returns(sale), returnBody(line, "\"cashRefundMethod\":\"MOBILE_MONEY\""))
            .expect(422);
    assertThat(unnamed.string("$.reason")).isEqualTo("refund_reference_required");
    assertThat(unnamed.string("$.field")).isEqualTo("refundReference");
    assertThat(
            till.post(
                    returns(sale),
                    returnBody(
                        line, "\"cashRefundMethod\":\"MOBILE_MONEY\",\"refundReference\":\"   \""))
                .expect(422)
                .string("$.reason"))
        .isEqualTo("refund_reference_required");

    // By mobile money instead: the line says the cash share went back another way, and where.
    Response mobile =
        till.post(
                returns(sale),
                returnBody(
                    line,
                    "\"cashRefundMethod\":\"MOBILE_MONEY\",\"refundReference\":\" +255712345678 \""))
            .expect(201);
    assertThat(mobile.string("$.data.refundMethod")).isEqualTo("MOBILE_MONEY");
    assertThat(mobile.json().read("$.data.refunds", List.class)).hasSize(1);
    assertThat(mobile.string("$.data.refunds[0].method")).isEqualTo("MOBILE_MONEY");
    assertThat(mobile.string("$.data.refunds[0].insteadOf")).isEqualTo("CASH");
    assertThat(mobile.string("$.data.refunds[0].reference")).isEqualTo("+255712345678");
    assertThat(money(mobile, "$.data.refunds[0].amount")).isEqualTo(PRICE);
    assertThat(mobile.optional("$.data.voucherCode")).isNull();
    // Kept on the return, and in the audit trail.
    Response kept = till.get("/api/v1/sale-returns?limit=10").expect(200);
    assertThat(
            kept.json()
                .read(
                    "$.data.items[?(@.uid == '%s')].refunds[0].reference"
                        .formatted(mobile.string("$.data.uid")),
                    List.class))
        .containsExactly("+255712345678");
    Response audit = admin.get("/api/v1/audit?entityType=SaleReturnRefund&limit=50").expect(200);
    assertThat(
            audit
                .json()
                .read(
                    "$.data.items[?(@.after.method == 'MOBILE_MONEY')].after.reference",
                    List.class))
        .containsExactly("+255712345678");

    // By a new voucher: its code comes back once, in the answer to the return.
    Response voucher =
        till.post(returns(sale), returnBody(line, "\"cashRefundMethod\":\"VOUCHER\"")).expect(201);
    String code = voucher.string("$.data.voucherCode");
    assertThat(code).hasSizeGreaterThanOrEqualTo(8);
    String masked = "••••" + code.substring(code.length() - 4);
    assertThat(voucher.string("$.data.refunds[0].method")).isEqualTo("VOUCHER");
    assertThat(voucher.string("$.data.refunds[0].insteadOf")).isEqualTo("CASH");
    assertThat(voucher.string("$.data.refunds[0].reference")).isEqualTo(masked);
    Response vouchers = admin.get("/api/v1/vouchers?limit=10").expect(200);
    assertThat(vouchers.string("$.data.items[0].code")).isEqualTo(masked);
    assertThat(vouchers.string("$.data.items[0].paidBy")).isEqualTo("REFUND");
    assertThat(money(vouchers, "$.data.items[0].balance")).isEqualTo(PRICE);
    Response listed = till.get("/api/v1/sale-returns?limit=10").expect(200);
    // Shown in full only in the answer to the return.
    assertThat(listed.body()).doesNotContain(code);

    // The new voucher spends at the till like any other.
    sell(
            null,
            1,
            "{\"method\":\"VOUCHER\",\"amount\":%s,\"reference\":\"%s\"}".formatted(PRICE, code))
        .expect(201);

    // The drawer paid out nothing: it closes with a true count of its float.
    Response closed = till.post("/api/v1/shifts/close", "{\"countedCash\":5000}").expect(200);
    assertThat(money(closed, "$.data.cashRefunds")).isEqualTo(0.0);
    assertThat(money(closed, "$.data.expectedCash")).isEqualTo(5_000.0);
    assertThat(money(closed, "$.data.variance")).isEqualTo(0.0);

    // The books: the mobile money refund left 1020; the voucher's value was booked to 2300 and
    // spent from it again.
    eventually(() -> ledger("1020") == -PRICE);
    eventually(() -> ledger("2300") == 0.0);
  }

  @Test
  @DisplayName("api#144: a cash refund the drawer holds, to the shilling, goes ahead in cash")
  void refundTheDrawerHoldsGoesAhead() {
    till.post("/api/v1/shifts/open", "{\"openingFloat\":0}").expect(201);
    Response sale = sell(null, 1, payment("CASH", PRICE, null)).expect(201);
    Response refunded =
        till.post(returns(sale), returnBody(sale.string("$.data.lines[0].uid"), null)).expect(201);
    assertThat(refunded.string("$.data.refunds[0].method")).isEqualTo("CASH");
    assertThat(refunded.optional("$.data.refunds[0].insteadOf")).isNull();
    Response closed = till.post("/api/v1/shifts/close", "{\"countedCash\":0}").expect(200);
    assertThat(money(closed, "$.data.cashRefunds")).isEqualTo(PRICE);
    assertThat(money(closed, "$.data.expectedCash")).isEqualTo(0.0);
  }

  @Test
  @DisplayName(
      "api#144: with no drawer kept (no open shift at the branch), a cash refund is not weighed")
  void noDrawerNoCap() {
    Response sale = sell(null, 1, payment("CASH", PRICE, null)).expect(201);
    Response refunded =
        till.post(returns(sale), returnBody(sale.string("$.data.lines[0].uid"), null)).expect(201);
    assertThat(refunded.string("$.data.refunds[0].method")).isEqualTo("CASH");
  }

  @Test
  @DisplayName(
      "api#144: a customer's cash refund the drawer cannot pay goes onto the customer's account")
  void refundToTheCustomersAccount() {
    Response sale =
        sell("\"customerUid\":\"%s\"".formatted(clinic), 1, payment("CASH", PRICE, null))
            .expect(201);
    String line = sale.string("$.data.lines[0].uid");
    till.post("/api/v1/shifts/open", "{\"openingFloat\":0}").expect(201);
    Response refused = till.post(returns(sale), returnBody(line, null)).expect(422);
    assertThat(refused.string("$.reason")).isEqualTo("refund_exceeds_drawer");
    assertThat(money(refused, "$.available")).isEqualTo(0.0);
    assertThat(refused.json().read("$.alternatives", List.class))
        .containsExactly("MOBILE_MONEY", "VOUCHER", "ACCOUNT_CREDIT");

    Response kept =
        till.post(returns(sale), returnBody(line, "\"cashRefundMethod\":\"ACCOUNT_CREDIT\""))
            .expect(201);
    assertThat(kept.string("$.data.refunds[0].method")).isEqualTo("ACCOUNT_CREDIT");
    assertThat(kept.string("$.data.refunds[0].insteadOf")).isEqualTo("CASH");
    // Account credit the customer may spend: a credit balance, and 1100 agrees.
    assertThat(
            money(
                admin.get("/api/v1/receivables/accounts/" + clinic).expect(200), "$.data.balance"))
        .isEqualTo(-PRICE);
    eventually(() -> ledger("1100") == -PRICE);
  }

  @Test
  @DisplayName(
      "api#144: the cash share is paid instead by mobile money, a voucher or a customer's account"
          + " only, never with a foreign refund currency")
  void cashRefundMethodRules() {
    Response sale = sell(null, 1, payment("CASH", PRICE, null)).expect(201);
    String line = sale.string("$.data.lines[0].uid");
    for (String asked :
        List.of(
            "\"cashRefundMethod\":\"CARD\"",
            "\"cashRefundMethod\":\"INSURANCE\"",
            "\"cashRefundMethod\":\"ACCOUNT_CREDIT\"",
            "\"cashRefundMethod\":\"MOBILE_MONEY\",\"refundCurrency\":\"USD\"")) {
      Response refused = till.post(returns(sale), returnBody(line, asked)).expect(422);
      assertThat(refused.string("$.reason")).as(asked).isEqualTo("cash_refund_method_not_allowed");
      assertThat(refused.string("$.field")).isEqualTo("cashRefundMethod");
    }
    assertThat(
            till.post(returns(sale), returnBody(line, "\"cashRefundMethod\":\"CHEAP\""))
                .expect(422)
                .string("$.field"))
        .isEqualTo("cashRefundMethod");
    // A refundMethod naming the chosen way is accepted with it, from a drawer that cannot pay.
    till.post("/api/v1/shifts/open", "{\"openingFloat\":0}").expect(201);
    Response named =
        till.post(
                returns(sale),
                returnBody(
                    line,
                    "\"cashRefundMethod\":\"MOBILE_MONEY\",\"refundMethod\":\"MOBILE_MONEY\","
                        + "\"refundReference\":\"QK7H2M9XLP\""))
            .expect(201);
    assertThat(named.string("$.data.refundMethod")).isEqualTo("MOBILE_MONEY");
  }

  @Test
  @DisplayName(
      "api#144: a cash share paid another way still counts as the cash tender's in the next"
          + " return's split")
  void laterReturnsSplitByTheTenderOwed() {
    Response sale =
        sell(
                null,
                2,
                payment("CASH", PRICE, null),
                "{\"method\":\"MOBILE_MONEY\",\"amount\":%s,\"channel\":\"MPESA\",\"reference\":\"MP-1\"}"
                    .formatted(PRICE))
            .expect(201);
    String line = sale.string("$.data.lines[0].uid");
    // A drawer that cannot pay the 5,000 cash share: it goes onto a voucher.
    till.post("/api/v1/shifts/open", "{\"openingFloat\":0}").expect(201);
    Response first =
        till.post(returns(sale), returnBody(line, "\"cashRefundMethod\":\"VOUCHER\"")).expect(201);
    assertThat(refunded(first, "VOUCHER")).isEqualTo(5_000.0);
    assertThat(refunded(first, "MOBILE_MONEY")).isEqualTo(5_000.0);

    // No drawer kept now: the next cash share goes back in cash.
    till.post("/api/v1/shifts/close", "{\"countedCash\":0}").expect(200);
    Response last = till.post(returns(sale), returnBody(line, null)).expect(201);
    // Each tender gets back what is left of it: 5,000 cash and 5,000 mobile money.
    assertThat(refunded(last, "CASH")).isEqualTo(5_000.0);
    assertThat(refunded(last, "MOBILE_MONEY")).isEqualTo(5_000.0);
  }

  @Test
  @DisplayName(
      "api#154: the cash share is paid another way only when the drawer cannot pay it: not with"
          + " no drawer kept, a drawer that holds it, or a refund with no cash share")
  void cashRefundMethodOnlyWhenTheDrawerCannotPay() {
    Response sale = sell(null, 2, payment("CASH", 2 * PRICE, null)).expect(201);
    String line = sale.string("$.data.lines[0].uid");
    String mobile = "\"cashRefundMethod\":\"MOBILE_MONEY\",\"refundReference\":\"+255712345678\"";

    // No drawer kept (no open shift): a plain cash refund would go ahead.
    Response noDrawer = till.post(returns(sale), returnBody(line, mobile)).expect(422);
    assertThat(noDrawer.string("$.reason")).isEqualTo("cash_refund_method_not_needed");
    assertThat(noDrawer.string("$.field")).isEqualTo("cashRefundMethod");
    assertThat(money(noDrawer, "$.cashRefund")).isEqualTo(PRICE);
    assertThat(noDrawer.optional("$.available")).isNull();

    // A drawer holding 50,000 pays a 10,000 cash refund: no mobile money, voucher or account.
    till.post("/api/v1/shifts/open", "{\"openingFloat\":50000}").expect(201);
    for (String asked : List.of(mobile, "\"cashRefundMethod\":\"VOUCHER\"")) {
      Response refused = till.post(returns(sale), returnBody(line, asked)).expect(422);
      assertThat(refused.string("$.reason")).as(asked).isEqualTo("cash_refund_method_not_needed");
      assertThat(refused.string("$.field")).isEqualTo("cashRefundMethod");
      assertThat(money(refused, "$.available")).isEqualTo(50_000.0);
      assertThat(money(refused, "$.cashRefund")).isEqualTo(PRICE);
    }
    // Nothing was recorded and no voucher was issued.
    Response unchanged = till.get("/api/v1/sales/" + sale.string("$.data.uid")).expect(200);
    assertThat(unchanged.read("$.data.lines[0].returnedQuantity", Integer.class)).isZero();
    assertThat(
            admin
                .get("/api/v1/vouchers?limit=10")
                .expect(200)
                .json()
                .read("$.data.items", List.class))
        .isEmpty();
    // In cash it goes ahead.
    Response cash = till.post(returns(sale), returnBody(line, null)).expect(201);
    assertThat(cash.string("$.data.refunds[0].method")).isEqualTo("CASH");

    // A sale paid by mobile money has no cash share to pay another way.
    Response byMobile =
        sell(
                null,
                1,
                "{\"method\":\"MOBILE_MONEY\",\"amount\":%s,\"channel\":\"MPESA\",\"reference\":\"MP-2\"}"
                    .formatted(PRICE))
            .expect(201);
    Response noCash =
        till.post(returns(byMobile), returnBody(byMobile.string("$.data.lines[0].uid"), mobile))
            .expect(422);
    assertThat(noCash.string("$.reason")).isEqualTo("cash_refund_method_not_needed");
  }

  @Test
  @DisplayName(
      "api#154: a refund paid another way than the sale names the way in its approval's reference")
  void approvalNamesTheWayItIsPaid() {
    // 60,000 in cash, sold before the shift: above the approval limit and more than the drawer.
    Response sale = sell(null, 6, payment("CASH", 6 * PRICE, null)).expect(201);
    String number = sale.string("$.data.number");
    String body =
        ("{\"reason\":\"Changed mind\",\"cashRefundMethod\":\"MOBILE_MONEY\","
                + "\"refundReference\":\"QK7H2M9XLP\","
                + "\"lines\":[{\"saleLineUid\":\"%s\",\"quantity\":6}]}")
            .formatted(sale.string("$.data.lines[0].uid"));
    till.post("/api/v1/shifts/open", "{\"openingFloat\":0}").expect(201);

    Response refused = till.post(returns(sale), body).expect(403);
    assertThat(refused.string("$.reason")).isEqualTo("approval_required");
    assertThat(refused.string("$.action")).isEqualTo("REFUND");
    assertThat(refused.string("$.reference"))
        .isEqualTo(number + " paid by MOBILE_MONEY instead of CASH");

    // An approval for a refund in cash (the sale's number alone) does not cover it.
    String forCash = approve(6 * PRICE, number);
    assertThat(till.post(returns(sale), body, "X-Approval", forCash).expect(403).string("$.reason"))
        .isEqualTo("approval_invalid");
    String forMobile = approve(6 * PRICE, refused.string("$.reference"));
    Response approved = till.post(returns(sale), body, "X-Approval", forMobile).expect(201);
    assertThat(approved.string("$.data.refunds[0].method")).isEqualTo("MOBILE_MONEY");
    assertThat(approved.string("$.data.refunds[0].reference")).isEqualTo("QK7H2M9XLP");
  }

  // ------------------------------------------------------------------ helpers

  /** The owner, alone in the pharmacy, approves their own REFUND request. */
  private String approve(double amount, String reference) {
    return till.post(
            "/api/v1/approvals",
            "{\"action\":\"REFUND\",\"amount\":%s,\"reference\":\"%s\",\"login\":\"%s\",\"password\":\"%s\"}"
                .formatted(amount, reference, adminEmail, "Admin#2026x-strong"))
        .expect(201)
        .string("$.data.token");
  }

  private static String returns(Response sale) {
    return "/api/v1/sales/" + sale.string("$.data.uid") + "/returns";
  }

  private static String returnBody(String saleLine, String extra) {
    return """
        {"reason":"Changed mind",%s"lines":[{"saleLineUid":"%s","quantity":1}]}
        """
        .formatted(extra == null ? "" : extra + ",", saleLine);
  }

  private Response sell(String extra, int quantity, String... payments) {
    String body =
        """
        {"idempotencyKey":"%s","lines":[{"productUid":"%s","quantity":%d}],"payments":[%s]%s}
        """
            .formatted(
                UUID.randomUUID(),
                product,
                quantity,
                String.join(",", payments),
                extra == null ? "" : "," + extra);
    return till.post("/api/v1/sales", body);
  }

  private static String payment(String method, double amount, String currency) {
    return currency == null
        ? "{\"method\":\"%s\",\"amount\":%s}".formatted(method, amount)
        : "{\"method\":\"%s\",\"amount\":%s,\"currency\":\"%s\"}"
            .formatted(method, amount, currency);
  }

  private static double refunded(Response saleReturn, String method) {
    List<Object> amounts =
        saleReturn.json().read("$.data.refunds[?(@.method == '%s')].amount".formatted(method));
    return amounts.stream().mapToDouble(a -> Double.parseDouble(a.toString())).sum();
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

  private static double money(Response response, String path) {
    Object value = response.json().read(path);
    return value instanceof Number number
        ? number.doubleValue()
        : Double.parseDouble((String) value);
  }
}
