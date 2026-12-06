-- QA-FIN-5 (api#103): one supplier document is recorded once. A supplier's debit note reference
-- (any case, as typed) may appear on one debit note of that supplier only; the application refuses
-- a second (422 duplicate_debit_note) under a lock, and this partial unique index backs it.
--
-- Safe on real data: nothing is updated or deleted. The force on row-level security is lifted so
-- the count sees every pharmacy's notes (the owner sees none under it) and put back at the end.
-- The index is built only when no supplier already has two notes with one reference; otherwise
-- the duplicates are reported as a WARNING (pharmacy, supplier, reference, note numbers, up to 50)
-- and the index is left out, while the application check still refuses new duplicates. A later
-- migration builds it once those notes are corrected. The table is small (debit notes are rare),
-- so the build holds its write lock only briefly.
alter table purchasing.supplier_debit_notes no force row level security;

do $$
declare
  dupes bigint;
  listed text;
begin
  select count(*) into dupes from (
    select 1 from purchasing.supplier_debit_notes
     where supplier_reference is not null
     group by tenant_uid, supplier_uid, lower(supplier_reference)
    having count(*) > 1) d;
  if dupes = 0 then
    create unique index supplier_debit_notes_unique_reference
      on purchasing.supplier_debit_notes (tenant_uid, supplier_uid, lower(supplier_reference))
      where supplier_reference is not null;
  else
    select string_agg(format('%s supplier %s reference %s: %s', tenant_uid, supplier_uid,
                             reference, numbers), '; ')
      into listed
      from (select tenant_uid, supplier_uid, lower(supplier_reference) as reference,
                   string_agg(number, ', ' order by id) as numbers
              from purchasing.supplier_debit_notes
             where supplier_reference is not null
             group by tenant_uid, supplier_uid, lower(supplier_reference)
            having count(*) > 1
             order by 1, 2, 3
             limit 50) d;
    raise warning 'purchasing.supplier_debit_notes: % supplier reference(s) are on more than one'
      ' debit note; the unique index supplier_debit_notes_unique_reference is not built: %',
      dupes, listed;
  end if;
end
$$;

alter table purchasing.supplier_debit_notes force row level security;
