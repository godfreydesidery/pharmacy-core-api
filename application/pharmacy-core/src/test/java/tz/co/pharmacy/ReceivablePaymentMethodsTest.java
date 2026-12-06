package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;
import static tz.co.pharmacy.support.Api.eventually;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tz.co.pharmacy.support.Api;
import tz.co.pharmacy.support.Api.Response;
import tz.co.pharmacy.support.IntegrationTest;

/**
 * QA-FIN-9 (api#120): a customer paying their account pays with real money only. CREDIT and
 * ACCOUNT_CREDIT once gave a customer on a 0 limit spendable credit while the books moved nothing,
 * VOUCHER cut the voucher liability, INSURANCE booked an insurer debt with no claim, and an unknown
 * word posted as cash; the receivables ledger and GL 1100 then disagreed. The owner's decision of 6
 * Dec 2026: a method is required, and a payment above what is owed is a deposit only when the
 * request says so (this customer owes nothing, so every payment here is one).
 */
class ReceivablePaymentMethodsTest extends IntegrationTest {

  private static final String PASSWORD = "Admin#2026x-strong";

  private Api admin;
  private String customer;

  @BeforeEach
  void pharmacy() {
    Api anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "RP" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    String email = code.toLowerCase() + "@test.local";
    String tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Receipts %s","legalName":"Receipts %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Admin","email":"%s","password":"%s"}}
                """
                    .formatted(code, code, code, email, PASSWORD))
            .expect(201)
            .string("$.data.uid");
    admin = anonymous.as(anonymous.signIn(email, PASSWORD)).in(tenant, null);
    customer =
        admin
            .post(
                "/api/v1/customers",
                """
                {"name":"SEED R3 Methods","phone":"+255700000009","type":"WHOLESALE",
                 "creditLimit":0,"paymentTerms":"NET_30"}
                """)
            .expect(201)
            .string("$.data.uid");
  }

  @Test
  @DisplayName("QA-FIN-9: CREDIT, ACCOUNT_CREDIT, VOUCHER, INSURANCE or a made-up word: 422")
  void nonMoneyMethodsAreRefused() {
    for (String method : List.of("CREDIT", "ACCOUNT_CREDIT", "VOUCHER", "INSURANCE", "ZZZ")) {
      Response refused = pay(method, 1_000).expect(422);
      assertThat(refused.string("$.reason")).as(method).isEqualTo("invalid_payment_method");
      assertThat(refused.string("$.field")).as(method).isEqualTo("method");
    }

    // Nothing reached the account: no entry, no credit to spend on a 0 limit.
    Response account = admin.get("/api/v1/receivables/accounts/" + customer).expect(200);
    assertThat(money(account, "$.data.balance")).isZero();
    assertThat(money(account, "$.data.available")).isZero();
    assertThat(money(account, "$.data.unallocatedCredit")).isZero();
    assertThat(statementEntries()).isEmpty();
  }

  @Test
  @DisplayName(
      "QA-FIN-9: real money posts Dr cash, bank or mobile money / Cr 1100; GL equals ledger")
  void moneyMethodsPostToTheirMoneyAccount() {
    // A refused attempt first: it must leave no trace in the books below.
    pay("CREDIT", 9_999).expect(422);

    pay("CASH", 1_000).expect(201);
    pay("card", 2_000).expect(201);
    pay("MOBILE_MONEY", 3_000).expect(201);
    pay("BANK_TRANSFER", 4_000).expect(201);
    pay("CHEQUE", 5_000).expect(201);
    // No method named: refused now (it once defaulted to cash), and nothing reaches the books.
    for (String blank : java.util.Arrays.asList(null, "", "  ")) {
      Response refused = pay(blank, 600).expect(422);
      assertThat(refused.string("$.reason")).isEqualTo("payment_method_required");
      assertThat(refused.string("$.field")).isEqualTo("method");
    }
    pay("CASH", 600).expect(201);
    assertThat(statementEntries()).hasSize(6);
    double balance =
        money(admin.get("/api/v1/receivables/accounts/" + customer).expect(200), "$.data.balance");
    assertThat(balance).isEqualTo(-15_600.0);

    eventually(() -> payments().size() == 6);
    assertThat(paymentLines("1000", "debit")).isEqualTo(1_600.0);
    assertThat(paymentLines("1010", "debit")).isEqualTo(11_000.0);
    assertThat(paymentLines("1020", "debit")).isEqualTo(3_000.0);
    assertThat(paymentLines("1100", "credit")).isEqualTo(15_600.0);
    // No payment touched a receivable's debit side, the voucher liability or the insurer debt.
    assertThat(paymentLines("1100", "debit")).isZero();
    assertThat(paymentLines("2300", "debit")).isZero();
    assertThat(paymentLines("1110", "debit")).isZero();
    for (Map<String, Object> entry : payments()) {
      assertThat((List<?>) entry.get("lines")).as(String.valueOf(entry)).hasSize(2);
    }

    // The receivables ledger and GL 1100 say the same.
    assertThat(ledgerBalance("1100")).isEqualTo(balance);
  }

  private Response pay(String method, double amount) {
    return admin.post(
        "/api/v1/receivables/payments",
        "{\"customerUid\":\"%s\",\"amount\":%s,\"currency\":\"TZS\",\"deposit\":true%s}"
            .formatted(customer, amount, method == null ? "" : ",\"method\":\"" + method + "\""));
  }

  private List<Object> statementEntries() {
    return admin
        .get("/api/v1/receivables/accounts/" + customer + "/statement")
        .expect(200)
        .json()
        .read("$.data.entries.items");
  }

  private List<Map<String, Object>> payments() {
    return admin
        .get("/api/v1/journal?limit=100")
        .expect(200)
        .json()
        .read("$.data.items[?(@.sourceType == 'CUSTOMER_PAYMENT')]");
  }

  private double paymentLines(String account, String side) {
    List<Object> values =
        admin
            .get("/api/v1/journal?limit=100")
            .expect(200)
            .json()
            .read(
                "$.data.items[?(@.sourceType == 'CUSTOMER_PAYMENT')].lines[?(@.accountCode == '%s')].%s"
                    .formatted(account, side));
    return values.stream().mapToDouble(ReceivablePaymentMethodsTest::number).sum();
  }

  /** The ledger balance of an asset account: debits less credits over the whole journal. */
  private double ledgerBalance(String account) {
    Response journal = admin.get("/api/v1/journal?limit=100").expect(200);
    List<Object> debits =
        journal
            .json()
            .read("$.data.items[*].lines[?(@.accountCode == '%s')].debit".formatted(account));
    List<Object> credits =
        journal
            .json()
            .read("$.data.items[*].lines[?(@.accountCode == '%s')].credit".formatted(account));
    return debits.stream().mapToDouble(ReceivablePaymentMethodsTest::number).sum()
        - credits.stream().mapToDouble(ReceivablePaymentMethodsTest::number).sum();
  }

  private static double money(Response response, String path) {
    return number(response.json().read(path));
  }

  private static double number(Object value) {
    if (value == null) {
      return 0;
    }
    return value instanceof Number n ? n.doubleValue() : Double.parseDouble(value.toString());
  }
}
