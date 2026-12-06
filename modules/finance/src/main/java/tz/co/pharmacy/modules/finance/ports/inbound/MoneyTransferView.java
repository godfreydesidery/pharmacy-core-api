package tz.co.pharmacy.modules.finance.ports.inbound;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** A recorded money transfer, with the accounts of the chart it moved money between. */
public record MoneyTransferView(
    UUID uid,
    String number,
    UUID branchUid,
    MoneyAccount fromAccount,
    String fromAccountCode,
    MoneyAccount toAccount,
    String toAccountCode,
    BigDecimal amount,
    LocalDate transferDate,
    String reference,
    Instant createdAt,
    String createdBy) {}
