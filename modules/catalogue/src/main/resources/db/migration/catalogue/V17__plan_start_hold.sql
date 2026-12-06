-- A pricing plan is re-checked on its start date (the owner's decision of 6 Dec 2026). A plan saved
-- to start later is not judged against Normal Sale when it is saved; on its first day the daily
-- check judges it against the Normal prices of that day, and when it holds prices that need a
-- manager's DEEP_PRICE approval it is held: it prices no sale until a manager releases it, or a save
-- passes the deep-price check.
--
-- Additive and safe on real data: three nullable columns, no default, no rewrite, no index.
--   held_at         when the plan was held; null: not held (every existing plan).
--   held_reason     why, as a manager reads it.
--   start_check_on  the start date still to check; null: nothing to check.
alter table catalogue.price_lists
  add column held_at        timestamptz,
  add column held_reason    text,
  add column start_check_on date;

-- Plans already saved to start today or later were never judged against Normal: their start is
-- checked like a new plan's. Plans that started before today keep pricing as they do (they are not
-- held on the day of the upgrade). Row-level security is forced on the table, so it is lifted for
-- this backfill (every pharmacy's rows) and put back.
alter table catalogue.price_lists no force row level security;

update catalogue.price_lists
   set start_check_on = valid_from
 where active
   and valid_from is not null
   and valid_from >= current_date
   and (valid_to is null or valid_to >= valid_from);

alter table catalogue.price_lists force row level security;
