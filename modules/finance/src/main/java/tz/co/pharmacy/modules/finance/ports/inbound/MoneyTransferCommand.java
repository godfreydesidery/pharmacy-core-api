package tz.co.pharmacy.modules.finance.ports.inbound;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Money moved from one of the pharmacy's money accounts to another (api#145), such as the till's
 * takings banked: {@code fromAccount} and {@code toAccount} are CASH, BANK or MOBILE_MONEY; {@code
 * transferDate} null is today; {@code reference} the deposit slip, the transaction code or the
 * reason, always given.
 */
public record MoneyTransferCommand(
    String fromAccount,
    String toAccount,
    BigDecimal amount,
    LocalDate transferDate,
    String reference) {}
