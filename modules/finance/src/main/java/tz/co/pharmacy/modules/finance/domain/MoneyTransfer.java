package tz.co.pharmacy.modules.finance.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import tz.co.pharmacy.modules.finance.ports.inbound.MoneyAccount;
import tz.co.pharmacy.platform.persistence.TenantEntity;

/**
 * Money a branch moved between the pharmacy's own money accounts (api#145), such as the day's
 * takings banked. Recorded once and never changed; a wrong one is put right by a transfer back.
 */
@Getter
@Entity
@Table(schema = "finance", name = "money_transfers")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MoneyTransfer extends TenantEntity {

  @Column(nullable = false)
  private String number;

  @Column(nullable = false)
  private UUID branchUid;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private MoneyAccount fromAccount;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private MoneyAccount toAccount;

  @Column(nullable = false, precision = 14, scale = 2)
  private BigDecimal amount;

  @Column(nullable = false)
  private LocalDate transferDate;

  @Column(nullable = false)
  private String reference;

  public MoneyTransfer(
      String number,
      UUID branchUid,
      MoneyAccount fromAccount,
      MoneyAccount toAccount,
      BigDecimal amount,
      LocalDate transferDate,
      String reference) {
    this.number = number;
    this.branchUid = branchUid;
    this.fromAccount = fromAccount;
    this.toAccount = toAccount;
    this.amount = amount;
    this.transferDate = transferDate;
    this.reference = reference;
  }
}
