-- The owner's decision of 6 Dec 2026 (round 6): the built-in Pharmacist may transfer stock between
-- branches (inventory.transfer). New pharmacies get it from the presets. An existing pharmacy's
-- Pharmacist gets it unless the pharmacy edited the role.
--
-- Whether a role was edited is not recorded: roles carry no flag, updated_at and version also move
-- when a role is renamed or the recommended roles are applied, earlier migrations added
-- permissions without touching either, and the audit trail of role changes is subject to
-- retention. So the safe rule is used: the Pharmacist gets it only where its permissions are still
-- exactly the preset before this change (the 17 below, no more and no fewer). Any other Pharmacist
-- (edited by the pharmacy, or still on an older preset) is left as it is; its admin can add the
-- permission in the role editor. A pharmacy's own roles are not touched.
--
-- Idempotent: once added, the role no longer matches the old preset, and the insert does nothing
-- on conflict. Row-level security is forced on both tables, so it is lifted for this backfill and
-- put back (as V17 to V26 do).
alter table access.roles no force row level security;
alter table access.role_permissions no force row level security;

insert into access.role_permissions (role_id, permission)
select r.id, 'inventory.transfer' from access.roles r
 where r.system
   and r.code = 'PHARMACIST'
   and (select count(*) from access.role_permissions p where p.role_id = r.id) = 17
   and not exists (
         select 1 from access.role_permissions p
          where p.role_id = r.id
            and p.permission not in ('dashboard.view', 'sales.sell', 'sales.view', 'sales.discount',
                                     'sales.credit', 'inventory.view', 'catalogue.view',
                                     'partners.view', 'partners.manage', 'purchasing.view',
                                     'purchasing.receive', 'reports.view', 'sales.dispense_rx',
                                     'health.view', 'adr.report', 'partners.create_at_till',
                                     'inventory.cost'))
on conflict do nothing;

alter table access.role_permissions force row level security;
alter table access.roles force row level security;
