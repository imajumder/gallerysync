-- ============================================================================
--  Photo sync — verify the backend setup. Read-only; changes nothing.
--  Run after supabase/setup.sql. Every row must report ok = true.
--  The last row is a summary: "ALL CHECKS PASSED" with the failure count.
-- ============================================================================

-- Fail with a readable message instead of 42P01 when setup.sql was never applied
-- or was rolled back. Without this, a missing table breaks the whole check list
-- at check 2 and the real cause (nothing ran) stays hidden.
do $guard$
begin
  if to_regclass('public.photos') is null then
    raise exception 'public.photos is missing: supabase/setup.sql has not been applied to this project'
      using hint = 'SQL Editor -> New query -> paste ALL of setup.sql -> Run. It is one transaction: a single error anywhere (often a storage policy near the end) rolls back every table, so check the result reads "Success. No rows returned".';
  end if;
  if to_regclass('public.schema_version') is null then
    raise exception 'public.schema_version is missing: setup.sql did not commit'
      using hint = 'Re-run all of supabase/setup.sql and read the error, if any.';
  end if;
end
$guard$;

with checks as (
  select 1 as ord, 'photos table exists' as check_name,
         exists (select 1
                   from pg_class c
                   join pg_namespace n on n.oid = c.relnamespace
                  where n.nspname = 'public' and c.relname = 'photos' and c.relkind = 'r') as ok,
         'public.photos' as detail

  union all
  select 2, 'schema_version is 2 or newer (videos)',
         coalesce((select version >= 2 from public.schema_version where id = 1), false),
         coalesce((select 'version ' || version::text from public.schema_version where id = 1), 'no row')

  union all
  select 3, 'row level security enabled',
         coalesce((select relrowsecurity
                     from pg_class c
                     join pg_namespace n on n.oid = c.relnamespace
                    where n.nspname = 'public' and c.relname = 'photos'), false),
         'ALTER TABLE public.photos ENABLE ROW LEVEL SECURITY'

  union all
  select 4, 'row level security forced (owner included)',
         coalesce((select relforcerowsecurity
                     from pg_class c
                     join pg_namespace n on n.oid = c.relnamespace
                    where n.nspname = 'public' and c.relname = 'photos'), false),
         'ALTER TABLE public.photos FORCE ROW LEVEL SECURITY'

  union all
  select 5, 'four policies on photos',
         (select count(*) from pg_policies
           where schemaname = 'public' and tablename = 'photos') = 4,
         'select, insert, update, delete'

  union all
  select 6, 'anon has no privileges on photos',
         (select count(*) from information_schema.role_table_grants
           where table_schema = 'public' and table_name = 'photos' and grantee = 'anon') = 0,
         'the publishable key alone must not reach the table'

  union all
  select 7, 'columns present (18)',
         (select count(*) from information_schema.columns
           where table_schema = 'public' and table_name = 'photos') >= 18,
         'id .. updated_at'

  union all
  select 8, 'state machine check constraint present',
         exists (select 1 from pg_constraint
                  where conname = 'photos_state_check'
                    and conrelid = to_regclass('public.photos')),
         'pending | uploaded | downloaded | purged'

  union all
  select 9, 'immutability / transition triggers present',
         (select count(*) from pg_trigger
           where not tgisinternal
             and tgrelid = to_regclass('public.photos')
             and tgname in ('photos_state_guard', 'photos_touch_updated_at')) = 2,
         'photos_state_guard, photos_touch_updated_at'

  union all
  select 10, 'unique keys on (owner, hash) and (owner, key)',
         (select count(*) from pg_constraint
           where contype = 'u' and conrelid = to_regclass('public.photos')) = 2,
         'photos_owner_hash_key, photos_owner_object_key'

  union all
  select 11, 'purged_at is tied to state purged',
         exists (select 1 from pg_constraint
                  where conname = 'photos_purged_fields'
                    and conrelid = to_regclass('public.photos')),
         'photos_purged_fields'

  union all
  select 12, 'prune function exists',
         exists (select 1
                   from pg_proc p
                   join pg_namespace n on n.oid = p.pronamespace
                  where n.nspname = 'public' and p.proname = 'prune_purged_tombstones'),
         'public.prune_purged_tombstones(integer)'

  union all
  select 13, 'bucket photos exists, private, 50 MB cap',
         coalesce((select public = false and file_size_limit = 52428800
                     from storage.buckets where id = 'photos'), false),
         coalesce((select 'public=' || public::text || ', limit=' || coalesce(file_size_limit::text, 'none')
                     from storage.buckets where id = 'photos'), 'bucket missing')

  union all
  select 14, 'four storage object policies',
         (select count(*) from pg_policies
           where schemaname = 'storage' and tablename = 'objects'
             and policyname like 'photos_objects_%') = 4,
         'select, insert, update, delete scoped to the owner folder'

  union all
  select 15, 'no anonymous storage policy for photos',
         (select count(*) from pg_policies
           where schemaname = 'storage' and tablename = 'objects'
             and policyname like 'photos_%'
             and 'anon' = any(roles)) = 0,
         'only the authenticated role may touch the bucket'

  -- The video gates: a project can look perfect and still refuse every video
  -- row if any one of these three is the old image-only rule.
  union all
  select 16, 'mime_type check accepts video',
         coalesce((select pg_get_constraintdef(oid) ilike '%video/mp4%'
                     from pg_constraint
                    where conrelid = to_regclass('public.photos')
                      and conname = 'photos_mime_type_check'), false),
         'photos_mime_type_check must list video/mp4'

  union all
  select 17, 'object_key check accepts video',
         coalesce((select pg_get_constraintdef(oid) ilike '%mp4%'
                     from pg_constraint
                    where conrelid = to_regclass('public.photos')
                      and conname = 'photos_object_key_check'), false),
         'photos_object_key_check must allow .mp4'

  union all
  select 18, 'bucket accepts video',
         coalesce((select 'video/mp4' = any (allowed_mime_types)
                     from storage.buckets where id = 'photos'), false),
         'storage.buckets.allowed_mime_types'

  union all
  select 19, 'photos is in the realtime publication',
         exists (select 1 from pg_publication_tables
                  where pubname = 'supabase_realtime'
                    and schemaname = 'public' and tablename = 'photos'),
         'migrations/0003_realtime.sql'
)
select ord, check_name, ok, detail
  from checks
union all
select 9999, 'ALL CHECKS PASSED', bool_and(ok),
       (count(*) filter (where not ok))::text || ' failing'
  from checks
order by ord;
