package tz.co.pharmacy.modules.finance.ports.inbound;

/**
 * The pharmacy's own money accounts money is moved between (api#145): the till's cash, the bank and
 * the mobile-money wallet, each with its account of the chart.
 */
public enum MoneyAccount {
  CASH("1000"),
  BANK("1010"),
  MOBILE_MONEY("1020");

  private final String accountCode;

  MoneyAccount(String accountCode) {
    this.accountCode = accountCode;
  }

  /** The account of the chart the money sits in. */
  public String accountCode() {
    return accountCode;
  }
}
