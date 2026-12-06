package tz.co.pharmacy.modules.sales.ports.inbound;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A return. {@code refundTotal} is the base value booked at the sale. A refund in a foreign
 * currency also gives the amount paid back in it, the sale's and today's rates, and {@code
 * fxDifference} (base paid out − refundTotal): positive a realised exchange loss, negative a gain.
 * {@code refunds} is how the refund went back, the way the sale was paid; {@code refundMethod}
 * names the share the till chose to show (a return from before the split has one share, it). {@code
 * voucherCode} is the full code of a voucher issued for the refund's cash share ({@code
 * cashRefundMethod} VOUCHER), in the answer to the return only, for the cashier to hand over; null
 * everywhere else (the code spends the voucher, QA-SALES-5).
 */
public record SaleReturnView(
    UUID uid,
    String number,
    UUID saleUid,
    String saleNumber,
    String reason,
    PaymentMethod refundMethod,
    BigDecimal refundTotal,
    String refundCurrency,
    BigDecimal refundForeignAmount,
    BigDecimal saleExchangeRate,
    BigDecimal refundExchangeRate,
    BigDecimal fxDifference,
    List<SaleReturnLineView> lines,
    Instant createdAt,
    String createdBy,
    List<SaleRefundView> refunds,
    /* Its credit note's status (null: its sale had no fiscal receipt) and number, once issued. */
    FiscalStatus fiscalStatus,
    String fiscalReference,
    String voucherCode) {

  /** The same return with the code of the voucher issued for it, for the answer to the return. */
  public SaleReturnView withVoucherCode(String code) {
    return new SaleReturnView(
        uid,
        number,
        saleUid,
        saleNumber,
        reason,
        refundMethod,
        refundTotal,
        refundCurrency,
        refundForeignAmount,
        saleExchangeRate,
        refundExchangeRate,
        fxDifference,
        lines,
        createdAt,
        createdBy,
        refunds,
        fiscalStatus,
        fiscalReference,
        code);
  }
}
