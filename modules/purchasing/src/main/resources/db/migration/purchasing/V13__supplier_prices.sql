-- Each supplier's own price list (owner's request of 27 Dec 2026): what a product costs from that
-- supplier, per unit, in the pharmacy's base currency. An order to the supplier starts from it; a
-- product without one keeps starting from its own cost price. Kept for the whole pharmacy, one
-- price per supplier and product; the audit log has every change.
-- A new table only: no existing row is changed.
create table purchasing.supplier_prices (
  id             bigint generated always as identity primary key,
  uid            uuid not null unique,
  tenant_uid     uuid not null,
  supplier_uid   uuid not null,
  product_uid    uuid not null,
  product_name   text not null,
  unit_cost      numeric(14,2) not null check (unit_cost >= 0),
  created_at     timestamptz not null,
  created_by     text not null,
  created_by_uid uuid,
  updated_at     timestamptz,
  updated_by     text,
  updated_by_uid uuid,
  version        bigint not null default 0,
  unique (tenant_uid, supplier_uid, product_uid)
);
alter table purchasing.supplier_prices enable row level security;
alter table purchasing.supplier_prices force row level security;
create policy tenant_isolation on purchasing.supplier_prices
  using (tenant_uid = platform.current_tenant_uid())
  with check (tenant_uid = platform.current_tenant_uid());
grant select, insert, update, delete on purchasing.supplier_prices to ${application_role};
