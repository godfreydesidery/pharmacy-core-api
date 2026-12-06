-- A lost voucher voided and its balance reissued under a new code (owner's decision of 6 Dec
-- 2026): the new voucher names the one it replaces, the old one the voucher that replaced it.
-- Nullable columns with no default: recorded in the catalogue only, no rewrite of the table, and
-- every existing voucher keeps null in both (it replaced none and was replaced by none).
alter table sales.vouchers add column replaces_voucher_uid uuid;
alter table sales.vouchers add column replaced_by_voucher_uid uuid;
