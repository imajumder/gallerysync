-- ============================================================================
--  0002 - video MIME types (schema version 2)
--
--  For an EXISTING project only: Supabase Dashboard -> SQL Editor -> paste ->
--  Run. Idempotent: run it again after an earlier, partial version of this
--  migration - that is exactly what fixes "a video row is refused".
--
--  Why: three separate gates were written for images only -
--    * photos.mime_type   check   (the row's declared type)
--    * photos.object_key  check   (the key's extension)
--    * storage bucket allowed types (the uploaded bytes)
--  A video has to pass all three, and the first version of this migration
--  missed the object_key one.
-- ============================================================================

begin;

-- Replace the two row checks, whatever they ended up being named. Dropping by
-- definition instead of by name means an older project with a generated name
-- is fixed too, rather than silently keeping the image-only rule.
do $$
declare
  c record;
begin
  for c in
    select conname
      from pg_constraint
     where conrelid = 'public.photos'::regclass
       and contype = 'c'
       and (pg_get_constraintdef(oid) ilike '%mime_type%'
            or pg_get_constraintdef(oid) ilike '%object_key%')
  loop
    execute format('alter table public.photos drop constraint %I', c.conname);
  end loop;
end
$$;

alter table public.photos
  add constraint photos_mime_type_check
  check (mime_type in ('image/jpeg', 'image/png', 'image/webp', 'image/heic', 'image/heif',
                       'video/mp4', 'video/3gpp', 'video/webm', 'video/quicktime'));

alter table public.photos
  add constraint photos_object_key_check
  check (object_key ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/[0-9a-f]{2}/[0-9a-f]{64}\.(jpg|png|webp|heic|heif|mp4|3gp|webm|mov)$');

-- What the bucket accepts.
update storage.buckets
   set allowed_mime_types = array['image/jpeg', 'image/png', 'image/webp', 'image/heic', 'image/heif',
                                  'video/mp4', 'video/3gpp', 'video/webm', 'video/quicktime']
 where id = 'photos';

insert into public.schema_version (id, version)
values (1, 2)
on conflict (id) do update
  set version    = greatest(public.schema_version.version, excluded.version),
      applied_at = now();

commit;

-- Afterwards run supabase/verify.sql: every row must report ok = true.
