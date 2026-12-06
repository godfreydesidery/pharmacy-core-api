-- FX rounding goes to its own account (the owner's decision of 6 Dec 2026): the few minor units a
-- foreign-currency conversion leaves (a goods receipt's total converted once against its lines each
-- converted once, STD-17; a foreign customer payment's sub-cent difference) post to 7010 FX Rounding
-- Differences instead of 7000 FX Gains/Losses, so 7000 shows only realised exchange gains and losses.
-- Entries already posted to 7000 stay as they are (the journal is append-only).
--
-- 7010 joins the chart of every pharmacy that already has one; a pharmacy without a chart yet gets
-- the whole default chart, 7010 included, on its first posting (ChartOfAccounts). Each pharmacy in
-- turn, under its own row-level security (finance.accounts forces it, so the owner inserts only the
-- current pharmacy's rows). Rows are only inserted, and none twice: on conflict (tenant, code) do
-- nothing, so a pharmacy whose chart already has 7010 keeps its own row and the migration can run
-- again. No existing row is changed.
do $$
declare
  t uuid;
begin
  for t in select uid from tenancy.tenants loop
    perform set_config('pharmacy.tenant_uid', t::text, true);
    insert into finance.accounts
      (uid, tenant_uid, code, name, type, created_at, created_by, version)
    select gen_random_uuid(), t, '7010', 'FX Rounding Differences', 'EXPENSE', now(), 'system', 0
     where exists (select 1 from finance.accounts a where a.tenant_uid = t)
    on conflict (tenant_uid, code) do nothing;
  end loop;
  perform set_config('pharmacy.tenant_uid', '', true);
end
$$;
