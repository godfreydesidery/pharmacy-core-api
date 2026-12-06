package tz.co.pharmacy;

import static org.assertj.core.api.Assertions.assertThat;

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
 * The owner's decisions of 6 Dec 2026 on money: "Bank takings / move money" (api#145) records money
 * moved between cash (1000), the bank (1010) and mobile money (1020), posts it (Dr the account it
 * went to / Cr the one it came from) and audits it; a payment that takes one of them below zero is
 * saved with an {@code account_overdrawn} warning, not refused. FX rounding has its own account,
 * 7010 FX Rounding Differences, in every chart.
 */
class MoneyTransfersTest extends IntegrationTest {

  private static final String ADMIN_PASSWORD = "Mnazi#2026x-strong";
  private static final String STAFF_PASSWORD = "Mtende#2026x-strong";
  private static final String PATH = "/api/v1/finance/money-transfers";

  private Api anonymous;
  private Api admin;
  private Api hqAdmin;
  private Api secondAdmin;
  private String tenant;
  private String hq;

  @BeforeEach
  void pharmacy() {
    anonymous = api();
    Api root = anonymous.as(anonymous.signIn("root@test.local", "Root#Test2026"));
    String code = "MT" + UUID.randomUUID().toString().substring(0, 4).toUpperCase();
    String adminEmail = code.toLowerCase() + "@test.local";
    tenant =
        root.post(
                "/api/v1/platform/tenants",
                """
                {"code":"%s","name":"Moves %s","legalName":"Moves %s Ltd","country":"TZ",
                 "currency":"TZS","timezone":"Africa/Dar_es_Salaam",
                 "headOffice":{"code":"HQ","name":"Head Office"},
                 "admin":{"name":"Neema Owner","email":"%s","password":"%s"}}
                """
                    .formatted(code, code, code, adminEmail, ADMIN_PASSWORD))
            .expect(201)
            .string("$.data.uid");
    admin = anonymous.as(anonymous.signIn(adminEmail, ADMIN_PASSWORD)).in(tenant, null);
    hq = admin.get("/api/v1/auth/me").expect(200).string("$.data.memberships[0].branches[0].uid");
    String second =
        admin
            .post("/api/v1/branches", "{\"code\":\"B2\",\"name\":\"Second branch\"}")
            .expect(201)
            .string("$.data.uid");
    hqAdmin = admin.in(tenant, hq);
    secondAdmin = admin.in(tenant, second);
    admin
        .post(
            "/api/v1/opening-balances",
            "{\"cash\":100000,\"bank\":0,\"mobileMoney\":30000,\"inventory\":0}")
        .expect(201);
  }

  @Test
  @DisplayName(
      "api#145: the takings banked move 1000 to 1010 in one journal entry, listed and audited")
  void takingsBanked() {
    Response banked =
        hqAdmin
            .post(
                PATH,
                "{\"fromAccount\":\"CASH\",\"toAccount\":\"BANK\",\"amount\":60000,"
                    + "\"reference\":\"Deposit slip 0042\"}")
            .expect(201);
    String uid = banked.string("$.data.uid");
    String number = banked.string("$.data.number");
    assertThat(number).startsWith("MTR-");
    assertThat(banked.string("$.data.fromAccount")).isEqualTo("CASH");
    assertThat(banked.string("$.data.fromAccountCode")).isEqualTo("1000");
    assertThat(banked.string("$.data.toAccount")).isEqualTo("BANK");
    assertThat(banked.string("$.data.toAccountCode")).isEqualTo("1010");
    assertThat(banked.read("$.data.amount", Double.class)).isEqualTo(60_000.0);
    // Today in the pharmacy's time zone when not given.
    String today = banked.string("$.data.transferDate");
    assertThat(today).isNotBlank();
    assertThat(banked.string("$.data.reference")).isEqualTo("Deposit slip 0042");
    assertThat(banked.string("$.data.branchUid")).isEqualTo(hq);
    // Cash still holds 40,000: no warning.
    assertThat(banked.optional("$.warnings")).isNull();

    assertThat(ledger("1000")).isEqualTo(40_000.0);
    assertThat(ledger("1010")).isEqualTo(60_000.0);

    // One entry, MONEY_TRANSFER, at the branch: Dr 1010 / Cr 1000.
    Response journal = admin.get("/api/v1/journal?limit=100").expect(200);
    List<Object> entries =
        journal.json().read("$.data.items[?(@.sourceReference == '%s')]".formatted(number));
    assertThat(entries).hasSize(1);
    String entry = "$.data.items[?(@.sourceReference == '%s')]".formatted(number);
    assertThat(journal.json().<List<Object>>read(entry + ".sourceType"))
        .containsExactly("MONEY_TRANSFER");
    assertThat(journal.json().<List<Object>>read(entry + ".branchUid")).containsExactly(hq);
    assertThat(
            journal.json().<List<Object>>read(entry + ".lines[?(@.accountCode == '1010')].debit"))
        .singleElement()
        .satisfies(debit -> assertThat(Double.parseDouble(debit.toString())).isEqualTo(60_000.0));
    assertThat(
            journal.json().<List<Object>>read(entry + ".lines[?(@.accountCode == '1000')].credit"))
        .singleElement()
        .satisfies(credit -> assertThat(Double.parseDouble(credit.toString())).isEqualTo(60_000.0));

    // M-Pesa swept to the bank, at the second branch.
    secondAdmin
        .post(
            PATH,
            "{\"fromAccount\":\"mobile_money\",\"toAccount\":\"BANK\",\"amount\":10000.50,"
                + "\"reference\":\"M-Pesa sweep QX12\",\"transferDate\":\"%s\"}"
                    .formatted(LocalDate.parse(today).minusDays(1)))
        .expect(201);
    assertThat(ledger("1020")).isEqualTo(19_999.5);
    assertThat(ledger("1010")).isEqualTo(70_000.5);

    // The list: every branch from the pharmacy level, newest first; filtered by account and branch.
    Response all = admin.get(PATH).expect(200);
    assertThat(all.json().<List<Object>>read("$.data.items[*].uid")).hasSize(2);
    assertThat(all.string("$.data.items[1].uid")).isEqualTo(uid);
    assertThat(
            admin
                .get(PATH + "?account=CASH")
                .expect(200)
                .json()
                .<List<Object>>read("$.data.items[*].uid"))
        .containsExactly(uid);
    assertThat(
            admin
                .get(PATH + "?account=BANK")
                .expect(200)
                .json()
                .<List<Object>>read("$.data.items[*].uid"))
        .hasSize(2);
    assertThat(hqAdmin.get(PATH).expect(200).json().<List<Object>>read("$.data.items[*].uid"))
        .containsExactly(uid);
    assertThat(
            admin
                .get(PATH + "?from=" + today + "&to=" + today)
                .expect(200)
                .json()
                .<List<Object>>read("$.data.items[*].uid"))
        .containsExactly(uid);

    // Audited like every finance document.
    assertThat(
            admin
                .get("/api/v1/audit?entityType=MoneyTransfer&limit=20")
                .expect(200)
                .json()
                .<List<Object>>read("$.data.items[*].entityUid"))
        .contains(uid);
  }

  @Test
  @DisplayName(
      "api#145: a transfer, an expense or a supplier payment that overdraws an account is saved"
          + " with an account_overdrawn warning")
  void overdrawIsSavedWithAWarning() {
    // Mobile money holds 30,000: moving 50,000 leaves it at -20,000.
    Response moved =
        hqAdmin
            .post(
                PATH,
                "{\"fromAccount\":\"MOBILE_MONEY\",\"toAccount\":\"CASH\",\"amount\":50000,"
                    + "\"reference\":\"Float top-up\"}")
            .expect(201);
    assertThat(moved.string("$.warnings[0].reason")).isEqualTo("account_overdrawn");
    assertThat(moved.string("$.warnings[0].account")).isEqualTo("1020");
    assertThat(moved.read("$.warnings[0].balance", Double.class)).isEqualTo(-20_000.0);
    assertThat(moved.string("$.warnings[0].field")).isEqualTo("fromAccount");
    assertThat(moved.string("$.warnings[0].message")).contains("1020").contains("-20000.00");
    assertThat(ledger("1020")).isEqualTo(-20_000.0);

    // An expense from the bank, which holds nothing.
    Response expense =
        hqAdmin
            .post(
                "/api/v1/expenses",
                "{\"category\":\"RENT\",\"description\":\"December rent\",\"amount\":25000,"
                    + "\"paymentMethod\":\"BANK_TRANSFER\"}")
            .expect(201);
    assertThat(expense.string("$.warnings[0].reason")).isEqualTo("account_overdrawn");
    assertThat(expense.string("$.warnings[0].account")).isEqualTo("1010");
    assertThat(expense.read("$.warnings[0].balance", Double.class)).isEqualTo(-25_000.0);
    assertThat(expense.string("$.warnings[0].field")).isEqualTo("paymentMethod");

    // An expense the cash covers: no warning.
    Response covered =
        hqAdmin
            .post(
                "/api/v1/expenses",
                "{\"category\":\"SUPPLIES\",\"description\":\"Paper\",\"amount\":1000,"
                    + "\"paymentMethod\":\"CASH\"}")
            .expect(201);
    assertThat(covered.optional("$.warnings")).isNull();

    // A supplier payment on account from the bank.
    String supplier =
        admin
            .post("/api/v1/suppliers", "{\"name\":\"Lake Zone Drugs\",\"paymentTerms\":\"NET_30\"}")
            .expect(201)
            .string("$.data.uid");
    Response paid =
        hqAdmin
            .post(
                "/api/v1/finance/supplier-payments",
                "{\"supplierUid\":\"%s\",\"amount\":5000,\"paymentMethod\":\"BANK_TRANSFER\"}"
                    .formatted(supplier))
            .expect(201);
    assertThat(paid.string("$.warnings[0].reason")).isEqualTo("account_overdrawn");
    assertThat(paid.string("$.warnings[0].account")).isEqualTo("1010");
    assertThat(paid.read("$.warnings[0].balance", Double.class)).isEqualTo(-30_000.0);
  }

  @Test
  @DisplayName("api#145: a transfer names two different money accounts, an amount and a reference")
  void refusals() {
    assertThat(
            refused(
                "{\"fromAccount\":\"CASH\",\"toAccount\":\"CASH\",\"amount\":1,"
                    + "\"reference\":\"x\"}"))
        .isEqualTo("same_money_account");
    assertThat(
            refused(
                "{\"fromAccount\":\"RECEIVABLE\",\"toAccount\":\"CASH\",\"amount\":1,"
                    + "\"reference\":\"x\"}"))
        .isEqualTo("invalid_money_account");
    assertThat(
            refused(
                "{\"fromAccount\":\"CASH\",\"toAccount\":\"BANK\",\"amount\":0,"
                    + "\"reference\":\"x\"}"))
        .isEqualTo("invalid_amount");
    assertThat(
            refused(
                "{\"fromAccount\":\"CASH\",\"toAccount\":\"BANK\",\"amount\":1.005,"
                    + "\"reference\":\"x\"}"))
        .isEqualTo("invalid_amount");
    assertThat(
            refused(
                "{\"fromAccount\":\"CASH\",\"toAccount\":\"BANK\",\"amount\":1,"
                    + "\"reference\":\"  \"}"))
        .isEqualTo("transfer_reference_required");
    assertThat(
            refused(
                "{\"fromAccount\":\"CASH\",\"toAccount\":\"BANK\",\"amount\":1,"
                    + "\"reference\":\"x\",\"transferDate\":\"%s\"}"
                        .formatted(LocalDate.now().plusDays(2))))
        .isEqualTo("future_date");
    // Nothing was recorded or posted.
    assertThat(admin.get(PATH).expect(200).json().<List<Object>>read("$.data.items")).isEmpty();
    assertThat(ledger("1000")).isEqualTo(100_000.0);

    // At a branch only (the cash it moves is a branch's), and with finance.manage.
    assertThat(
            admin
                .post(
                    PATH,
                    "{\"fromAccount\":\"CASH\",\"toAccount\":\"BANK\",\"amount\":1,"
                        + "\"reference\":\"x\"}")
                .expect(403)
                .string("$.reason"))
        .isEqualTo("branch_required");
    Staff.Login login =
        Staff.login(admin, anonymous, "Till Cashier", "CASHIER", STAFF_PASSWORD, hq);
    Api cashier = anonymous.as(anonymous.signIn(login.signIn(), STAFF_PASSWORD)).in(tenant, hq);
    cashier
        .post(
            PATH,
            "{\"fromAccount\":\"CASH\",\"toAccount\":\"BANK\",\"amount\":1,\"reference\":\"x\"}")
        .expect(403);
  }

  @Test
  @DisplayName(
      "owner, 6 Dec 2026: every chart has 7010 FX Rounding Differences, an expense account")
  void fxRoundingAccount() {
    List<Object> rounding =
        admin.get("/api/v1/accounts").expect(200).json().read("$.data[?(@.code == '7010')]");
    assertThat(rounding).hasSize(1);
    assertThat(
            admin
                .get("/api/v1/accounts")
                .expect(200)
                .json()
                .<List<Object>>read("$.data[?(@.code == '7010')].name"))
        .containsExactly("FX Rounding Differences");
    assertThat(
            admin
                .get("/api/v1/accounts")
                .expect(200)
                .json()
                .<List<Object>>read("$.data[?(@.code == '7010')].type"))
        .containsExactly("EXPENSE");
  }

  // ------------------------------------------------------------------ helpers

  private String refused(String body) {
    return hqAdmin.post(PATH, body).expect(422).string("$.reason");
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
}
