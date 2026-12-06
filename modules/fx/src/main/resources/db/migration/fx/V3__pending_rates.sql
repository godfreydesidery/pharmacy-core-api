-- fx: a rate the automatic refresh held (owner's decision of 6 Dec 2026, api#151). A provider rate
-- more than the allowed change (20%) from the rate in use is not used: it waits here, PENDING,
-- until a manager accepts it (then it is recorded in exchange_rates and used) or rejects it, or a
-- later refresh clears it (back within the limit) or replaces it (still past the limit). At most one
-- PENDING row per pair. A new, empty table: no existing row is read or changed.

create table fx.pending_rates (
  id              bigint generated always as identity primary key,
  uid             uuid not null unique,
  tenant_uid      uuid not null,
  base            text not null check (base ~ '^[A-Z]{3}$'),
  quote           text not null check (quote ~ '^[A-Z]{3}$' and quote <> base),
  rate            numeric(24, 10) not null check (rate > 0),
  previous_rate   numeric(24, 10) not null check (previous_rate > 0),
  change_percent  numeric(12, 2) not null,
  source          text not null,
  arrived_on      date not null,
  status          text not null default 'PENDING'
                  check (status in ('PENDING', 'ACCEPTED', 'REJECTED', 'CLEARED', 'REPLACED')),
  decided_at      timestamptz,
  decided_by      text,
  decided_by_uid  uuid,
  created_at      timestamptz not null,
  created_by      text not null,
  created_by_uid  uuid,
  updated_at      timestamptz,
  updated_by      text,
  updated_by_uid  uuid,
  version         bigint not null default 0
);
create unique index pending_rates_one_per_pair
  on fx.pending_rates (tenant_uid, base, quote) where status = 'PENDING';
create index pending_rates_by_day on fx.pending_rates (tenant_uid, created_at desc, id desc);
alter table fx.pending_rates enable row level security;
alter table fx.pending_rates force row level security;
create policy tenant_isolation on fx.pending_rates
  using (tenant_uid = platform.current_tenant_uid())
  with check (tenant_uid = platform.current_tenant_uid());
grant select, insert, update on fx.pending_rates to ${application_role};
