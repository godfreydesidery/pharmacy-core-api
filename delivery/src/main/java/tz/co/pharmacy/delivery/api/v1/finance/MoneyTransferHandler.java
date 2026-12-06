package tz.co.pharmacy.delivery.api.v1.finance;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tz.co.pharmacy.delivery.api.Access;
import tz.co.pharmacy.delivery.api.AccessScope;
import tz.co.pharmacy.delivery.api.ApiResponse;
import tz.co.pharmacy.delivery.api.Idempotent;
import tz.co.pharmacy.delivery.api.Pages;
import tz.co.pharmacy.modules.finance.ports.inbound.MoneyAccount;
import tz.co.pharmacy.modules.finance.ports.inbound.MoneyTransferCommand;
import tz.co.pharmacy.modules.finance.ports.inbound.MoneyTransferView;
import tz.co.pharmacy.modules.finance.ports.inbound.MoneyTransfers;
import tz.co.pharmacy.platform.kernel.Checks;
import tz.co.pharmacy.platform.kernel.Page;
import tz.co.pharmacy.platform.kernel.Refusal;

/**
 * Bank takings / move money (api#145, the owner's decision of 6 Dec 2026): money moved between the
 * pharmacy's cash (1000), bank (1010) and mobile money (1020), each transfer posted to the ledger
 * (Dr the account it went to / Cr the one it came from) and audited.
 */
@RestController
@RequestMapping("/api/v1/finance/money-transfers")
public class MoneyTransferHandler {

  private final MoneyTransfers transfers;

  public MoneyTransferHandler(MoneyTransfers transfers) {
    this.transfers = transfers;
  }

  /**
   * {@code fromAccount} and {@code toAccount}: CASH, BANK or MOBILE_MONEY. {@code transferDate}
   * null is today. {@code reference}: the deposit slip, the transaction code or the reason, up to
   * 200 characters, required.
   */
  public record MoneyTransferRequest(
      String fromAccount,
      String toAccount,
      BigDecimal amount,
      LocalDate transferDate,
      String reference) {}

  /**
   * The transfers of the request's branch, or of every branch the caller may use, newest first;
   * {@code account} (CASH, BANK or MOBILE_MONEY, either side) and the dates are optional.
   */
  @GetMapping
  @Access(scope = AccessScope.TENANT_OPTIONAL_BRANCH, permission = "finance.view")
  public ApiResponse<Page<MoneyTransferView>> list(
      @RequestParam(required = false) String account,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) Integer limit) {
    MoneyAccount filter =
        account == null || account.isBlank()
            ? null
            : Checks.oneOf(MoneyAccount.class, account, "account");
    return ApiResponse.ok(
        transfers.list(filter, from, to, Pages.of(cursor, limit)), "Money transfers retrieved");
  }

  /**
   * Records the transfer at the request's branch. A transfer that leaves the account it came from
   * below zero in the books is saved, with an {@code account_overdrawn} warning.
   */
  @Idempotent
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @Access(scope = AccessScope.BRANCH, permission = "finance.manage")
  public ApiResponse<MoneyTransferView> record(@RequestBody MoneyTransferRequest body) {
    if (body == null) {
      throw Refusal.malformed("A transfer is required.");
    }
    return ApiResponse.created(
        transfers.record(
            new MoneyTransferCommand(
                body.fromAccount(),
                body.toAccount(),
                body.amount(),
                body.transferDate(),
                body.reference())),
        "Money transfer recorded");
  }
}
