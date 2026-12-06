package tz.co.pharmacy.modules.receivables.ports.inbound;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A payment on account. {@code amount} is in {@code currency} (null = the base currency); a foreign
 * payment needs {@code exchangeRate} (base units per 1 unit) or uses the day's rate. {@code
 * allocateTo} names the charges to settle, in order; empty settles the oldest first. {@code method}
 * is required (CASH, CARD, MOBILE_MONEY, BANK_TRANSFER or CHEQUE).
 *
 * <p>The owner's decision of 6 Dec 2026 (QA-FIN-9): a payment may not exceed what the customer
 * owes, unless {@code deposit} says the rest is to stay on the account as credit; a deposit above
 * the approval limit needs a manager (CUSTOMER_DEPOSIT).
 */
public record ReceivePaymentCommand(
    UUID customerUid,
    BigDecimal amount,
    String method,
    String reference,
    LocalDate date,
    List<UUID> allocateTo,
    String currency,
    BigDecimal exchangeRate,
    boolean deposit) {

  /** A payment that is not a deposit: it may settle no more than the customer owes. */
  public ReceivePaymentCommand(
      UUID customerUid,
      BigDecimal amount,
      String method,
      String reference,
      LocalDate date,
      List<UUID> allocateTo,
      String currency,
      BigDecimal exchangeRate) {
    this(customerUid, amount, method, reference, date, allocateTo, currency, exchangeRate, false);
  }
}
