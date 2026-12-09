-- ============================================================================
--  0002 - video MIME types (schema version 2)
--
--  For an EXISTING project only: Supabase Dashboard -> SQL Editor -> paste ->
--  Run. Idempotent, so running it twice is harmless. A fresh project can run
--  setup.sql instead, which already includes this.
--
--  Why: the table's mime_type check and the bucket's allowed types were written
--  for images. A video row would be refused by the database even though the
--  app uploaded it, so the queue would never leave `pending`.
-- ============================================================================

begin;

-- Column-level checks get the generated name <table>_<column>_check.
alter table public.photos drop constraint if exists photos_mime_type_check;

alter table public.photos
  add constraint photos_mime_type_check
  check (mime_type in ('image/jpeg', 'image/png', 'image/webp', 'image/heic', 'image/heif',
                       'video/mp4', 'video/3gpp', 'video/webm', 'video/quicktime'));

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

-- Afterwards, run supabase/verify.sql: every row must report ok = true.
