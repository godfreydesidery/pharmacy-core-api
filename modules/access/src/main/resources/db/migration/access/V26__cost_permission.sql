-- QA-AUTH-5 (owner's decision of 29 Nov 2026): cashiers do not see what the pharmacy paid. A new
-- permission, inventory.cost, now carries cost prices, batch unit costs, stock value at cost,
-- margins and profit. Row-level security is forced on both tables, so it is lifted for this
-- backfill and put back (as V17 to V21 do).
alter table access.roles no force row level security;
alter table access.role_permissions no force row level security;

-- Every built-in role but the Cashier gets it, as the presets do. A pharmacy's own role gets it
-- when it does work that needs cost (stock adjustments and transfers, purchasing, the catalogue,
-- the books or the reports), so nobody but cashiers loses sight of cost. A pharmacy's own role
-- that only sells and looks things up (a cashier by another name) does not: its admin can add it
-- in the role editor.
insert into access.role_permissions (role_id, permission)
select r.id, 'inventory.cost' from access.roles r
 where (r.system and r.code in ('ADMIN', 'BRANCH_MANAGER', 'PHARMACIST', 'STORE_KEEPER',
                                 'ACCOUNTANT'))
    or (not r.system
        and exists (select 1 from access.role_permissions p
                     where p.role_id = r.id
                       and p.permission in ('inventory.adjust', 'inventory.transfer',
                                            'purchasing.view', 'purchasing.manage',
                                            'purchasing.receive', 'catalogue.manage',
                                            'finance.view', 'finance.manage', 'reports.view')))
on conflict do nothing;

alter table access.role_permissions force row level security;
alter table access.roles force row level security;
