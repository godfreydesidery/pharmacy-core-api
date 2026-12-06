-- How a refund share was paid when not the way the sale was (owner's decision of 6 Dec 2026,
-- api#144): a cash share the drawer could not pay goes back by mobile money, a new voucher or the
-- customer's account, and instead_of keeps CASH, the way it was owed. original_reference keeps the
-- voucher code a voucher share was owed to when the money went onto the voucher that replaced it
-- (a lost voucher reissued, api#148), while reference names the voucher actually credited.
--
-- Safe on real data: two nullable columns with no default and no constraint are recorded in the
-- catalogue only; the table is neither rewritten nor scanned, and nothing is updated. Every
-- existing share keeps null in both (it went back the way the sale was paid, onto the voucher it
-- names).
alter table sales.sale_return_refunds add column instead_of text;
alter table sales.sale_return_refunds add column original_reference text;
