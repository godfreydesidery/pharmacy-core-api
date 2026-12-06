-- Bank takings / move money (api#145, the owner's decision of 6 Dec 2026): money moved between the
-- pharmacy's own money accounts, 1000 Cash, 1010 Bank and 1020 Mobile money, such as the till's
-- takings banked (1000 -> 1010) or the M-Pesa wallet swept to the bank (1020 -> 1010). Each
-- transfer is one journal entry (source MONEY_TRANSFER): Dr the account the money went to / Cr the
-- account it came from, at the branch that recorded it, subject to the period lock like an expense.
--   from_account, to_account  CASH, BANK or MOBILE_MONEY, never the same one
--   reference                 the deposit slip, the M-Pesa code or the reason, always given
-- A transfer is recorded once and never changed (the audit trail and the journal keep it); a wrong
-- one is put right by a transfer back.
--
-- A new table only: no existing row is changed.
create table finance.money_transfers (
  id             bigint generated always as identity primary key,
  uid            uuid not null unique,
  tenant_uid     uuid not null,
  number         text not null,
  branch_uid     uuid not null,
  from_account   text not null check (from_account in ('CASH', 'BANK', 'MOBILE_MONEY')),
  to_account     text not null check (to_account in ('CASH', 'BANK', 'MOBILE_MONEY')),
  amount         numeric(14,2) not null check (amount > 0),
  transfer_date  date not null,
  reference      text not null check (length(btrim(reference)) > 0),
  created_at     timestamptz not null,
  created_by     text not null,
  created_by_uid uuid,
  updated_at     timestamptz,
  updated_by     text,
  updated_by_uid uuid,
  version        bigint not null default 0,
  unique (tenant_uid, number),
  check (from_account <> to_account)
);
create index money_transfers_by_tenant_uid on finance.money_transfers (tenant_uid, uid);
create index money_transfers_by_tenant_branch_uid
  on finance.money_transfers (tenant_uid, branch_uid, uid);
create index money_transfers_by_tenant_date on finance.money_transfers (tenant_uid, transfer_date);
alter table finance.money_transfers enable row level security;
alter table finance.money_transfers force row level security;
create policy tenant_isolation on finance.money_transfers
  using (tenant_uid = platform.current_tenant_uid())
  with check (tenant_uid = platform.current_tenant_uid());
grant select, insert on finance.money_transfers to ${application_role};
