-- ============================================================================
--  Photo sync — Supabase backend setup, schema version 1
--  Run: Supabase Dashboard -> SQL Editor -> New query -> paste -> Run.
--  Idempotent: safe to run repeatedly, and again after an upgrade.
--
--  Companion files: supabase/verify.sql (read-only checks),
--                   docs/PROTOCOL.md (state machine and wire formats),
--                   supabase/migrations/README.md (how version 2 will land).
--
--  Everything here is per-user: the phone and the laptop both sign in as the
--  same Supabase Auth user, and row level security limits every row and every
--  object to that user. No service-role key is ever needed by a client.
-- ============================================================================

begin;

-- --------------------------------------------------------------- schema version
-- One row. `version` gates client behaviour: a client that speaks protocol v1
-- refuses to run against a schema it does not know (docs/PROTOCOL.md, E_SCHEMA).
create table if not exists public.schema_version (
  id         integer     primary key,
  version    integer     not null,
  applied_at timestamptz not null default now(),
  constraint schema_version_single_row check (id = 1)
);

-- ---------------------------------------------------------------------- photos
-- One row per photo. The row is created *before* the bytes are uploaded
-- (state 'pending'), so a crash can never leave invisible orphaned bytes:
-- every object in the bucket has a row, and every row is retryable.
create table if not exists public.photos (
  id                uuid        primary key default gen_random_uuid(),
  owner_id          uuid        not null default auth.uid()
                                references auth.users (id) on delete cascade,

  -- SHA-256 of the exact bytes, lowercase hex. This is the photo's identity:
  -- it dedupes re-uploads, names the object, and is re-checked on the laptop
  -- after download and again on disk before anything is deleted.
  content_hash      text        not null
                                check (content_hash ~ '^[0-9a-f]{64}$'),
  byte_size         bigint      not null
                                check (byte_size > 0 and byte_size <= 52428800),
  mime_type         text        not null
                                check (mime_type in ('image/jpeg', 'image/png',
                                                     'image/webp', 'image/heic', 'image/heif',
                                                     'video/mp4', 'video/3gpp',
                                                     'video/webm', 'video/quicktime')),

  -- Content-addressed: <owner_id>/<first 2 hex chars>/<hash>.<ext>
  -- Deterministic, so a retried upload is the same object, not a second copy.
  object_key        text        not null
                                check (object_key ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/[0-9a-f]{2}/[0-9a-f]{64}\.(jpg|png|webp|heic|heif|mp4|3gp|webm|mov)$'),

  -- Metadata only. The filename never enters the object key (no encoding
  -- surprises, no collisions, no path traversal) and is re-sanitised on Windows.
  original_filename text,
  captured_at       timestamptz,
  device_id         text        not null
                                check (char_length(device_id) between 1 and 64),

  -- pending -> uploaded -> downloaded -> purged   (see docs/PROTOCOL.md)
  state             text        not null default 'pending'
                                check (state in ('pending', 'uploaded', 'downloaded', 'purged')),
  uploaded_at       timestamptz,
  downloaded_at     timestamptz,
  purged_at         timestamptz,
  purged_reason     text        check (purged_reason in ('synced', 'abandoned')),
  download_count    integer     not null default 0 check (download_count >= 0),
  last_error        text,

  created_at        timestamptz not null default now(),
  updated_at        timestamptz not null default now(),

  -- One photo per owner, ever: a second device (or a retried job) re-sending
  -- the same bytes is a duplicate, not a new row.
  constraint photos_owner_hash_key     unique (owner_id, content_hash),
  constraint photos_owner_object_key   unique (owner_id, object_key),

  -- A purged row is a tombstone: it must carry purged_at, and only a purged
  -- row may carry it. This makes "purged" unsayable without a timestamp.
  constraint photos_purged_fields
    check ((state = 'purged') = (purged_at is not null))
);

comment on table public.photos is
  'Photo sync queue. Content-addressed; state machine enforced by trigger and by docs/PROTOCOL.md. Rows are tombstoned when purged and pruned after a year.';

-- The laptop asks for "everything uploaded, oldest first"; the phone counts
-- what is in flight for its status screen.
create index if not exists photos_state_created_idx
  on public.photos (state, created_at);
create index if not exists photos_owner_state_idx
  on public.photos (owner_id, state);

-- ------------------------------------------------------------------- triggers
create or replace function public.touch_updated_at()
returns trigger
language plpgsql
as $fn$
begin
  new.updated_at := now();
  return new;
end;
$fn$;

drop trigger if exists photos_touch_updated_at on public.photos;
create trigger photos_touch_updated_at
  before update on public.photos
  for each row execute function public.touch_updated_at();

-- Reject the transitions that would lose or mislabel a photo. Kept in the
-- database as well as in both clients because a single bad PATCH here means a
-- deleted cloud copy with no local copy — the one unrecoverable outcome.
create or replace function public.photos_state_guard()
returns trigger
language plpgsql
as $fn$
begin
  if new.owner_id     is distinct from old.owner_id
  or new.content_hash is distinct from old.content_hash
  or new.object_key   is distinct from old.object_key
  or new.byte_size    is distinct from old.byte_size
  or new.mime_type    is distinct from old.mime_type
  or new.device_id    is distinct from old.device_id then
    raise exception 'photos: owner_id, content_hash, object_key, byte_size, mime_type and device_id are immutable'
      using errcode = '22000';
  end if;

  if new.state is distinct from old.state then
    if not (
         (old.state = 'pending'  and new.state in ('uploaded', 'purged'))
      or (old.state = 'uploaded' and new.state = 'downloaded')
      or (old.state = 'downloaded' and new.state = 'purged')
    ) then
      raise exception 'photos: illegal transition % -> %', old.state, new.state
        using errcode = '22000';
    end if;

    -- Timestamps are server-authoritative; clients may omit them.
    if new.state = 'uploaded' then
      new.uploaded_at := coalesce(new.uploaded_at, now());

    elsif new.state = 'downloaded' then
      new.downloaded_at  := coalesce(new.downloaded_at, now());
      new.download_count := old.download_count + 1;

    elsif new.state = 'purged' then
      new.purged_at := coalesce(new.purged_at, now());
      new.purged_reason := coalesce(
        new.purged_reason,
        case when old.state = 'pending' then 'abandoned' else 'synced' end
      );
      -- A pending row never held verifiable bytes on a laptop, so the only
      -- honest reason to tombstone it is that it was abandoned.
      if old.state = 'pending' and new.purged_reason <> 'abandoned' then
        raise exception 'photos: pending rows may only be purged as abandoned'
          using errcode = '22000';
      end if;
    end if;
  end if;

  return new;
end;
$fn$;

drop trigger if exists photos_state_guard on public.photos;
create trigger photos_state_guard
  before update on public.photos
  for each row execute function public.photos_state_guard();

-- ------------------------------------------------------------------ realtime
-- The tray subscribes to this table so a delivered photo is picked up in
-- seconds instead of at the next poll. postgres_changes only streams tables
-- that are in the publication, and adding one twice is an error, hence the guard.
do $$
begin
  if exists (select 1 from pg_publication where pubname = 'supabase_realtime')
     and not exists (
       select 1 from pg_publication_tables
        where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = 'photos'
     ) then
    alter publication supabase_realtime add table public.photos;
  end if;
end
$$;

-- ---------------------------------------------------------- row level security
alter table public.photos enable row level security;
alter table public.photos force row level security;

revoke all on table public.photos from anon;
grant select, insert, update, delete on table public.photos to authenticated;

drop policy if exists photos_select_own on public.photos;
create policy photos_select_own on public.photos
  for select to authenticated
  using (owner_id = (select auth.uid()));

drop policy if exists photos_insert_own on public.photos;
create policy photos_insert_own on public.photos
  for insert to authenticated
  with check (owner_id = (select auth.uid()));

drop policy if exists photos_update_own on public.photos;
create policy photos_update_own on public.photos
  for update to authenticated
  using (owner_id = (select auth.uid()))
  with check (owner_id = (select auth.uid()));

-- Tombstones are the only deletable rows, and not before the retention floor.
-- Deleting a live row would erase the queue entry for a photo still in the
-- bucket; deleting a fresh tombstone would let the phone re-upload a photo the
-- laptop already has.
drop policy if exists photos_delete_own on public.photos;
create policy photos_delete_own on public.photos
  for delete to authenticated
  using (owner_id = (select auth.uid())
         and state = 'purged'
         and purged_at < now() - interval '30 days');

-- ------------------------------------------------------------ tombstone pruning
-- Called by either client now and then (or by hand). RLS scopes it to the
-- caller; the retention floor matches the delete policy above.
create or replace function public.prune_purged_tombstones(retention_days integer default 365)
returns integer
language sql
security invoker
set search_path = public, pg_temp
as $fn$
  with gone as (
    delete from public.photos
     where state = 'purged'
       and purged_at < now() - make_interval(days => greatest(retention_days, 30))
    returning 1
  )
  select count(*)::integer from gone;
$fn$;

revoke all on function public.prune_purged_tombstones(integer) from public;
grant execute on function public.prune_purged_tombstones(integer) to authenticated;

-- ------------------------------------------------------------- storage bucket
-- Private, 50 MB cap (the Free plan maximum), photos and videos. `public = false`
-- is re-asserted on every run so an accidental flip in the dashboard is undone.
insert into storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
values (
  'photos',
  'photos',
  false,
  52428800,
  array['image/jpeg', 'image/png', 'image/webp', 'image/heic', 'image/heif',
        'video/mp4', 'video/3gpp', 'video/webm', 'video/quicktime']
)
on conflict (id) do update
  set public             = false,
      file_size_limit    = excluded.file_size_limit,
      allowed_mime_types = excluded.allowed_mime_types;

-- Object access keys off the owner's folder. The first path segment is the
-- owner id, so one user can never read or delete another user's object even if
-- they guess a hash.
drop policy if exists photos_objects_select_own on storage.objects;
create policy photos_objects_select_own on storage.objects
  for select to authenticated
  using (bucket_id = 'photos'
         and (storage.foldername(name))[1] = (select auth.uid())::text);

drop policy if exists photos_objects_insert_own on storage.objects;
create policy photos_objects_insert_own on storage.objects
  for insert to authenticated
  with check (bucket_id = 'photos'
              and (storage.foldername(name))[1] = (select auth.uid())::text);

drop policy if exists photos_objects_update_own on storage.objects;
create policy photos_objects_update_own on storage.objects
  for update to authenticated
  using (bucket_id = 'photos'
         and (storage.foldername(name))[1] = (select auth.uid())::text)
  with check (bucket_id = 'photos'
              and (storage.foldername(name))[1] = (select auth.uid())::text);

drop policy if exists photos_objects_delete_own on storage.objects;
create policy photos_objects_delete_own on storage.objects
  for delete to authenticated
  using (bucket_id = 'photos'
         and (storage.foldername(name))[1] = (select auth.uid())::text);

-- --------------------------------------------------------------- version stamp
-- 2 = the video MIME types. A project still on 1 runs migrations/0002 first.
insert into public.schema_version (id, version)
values (1, 2)
on conflict (id) do update
  set version    = greatest(public.schema_version.version, excluded.version),
      applied_at = now();

commit;

-- After running this, run supabase/verify.sql: every row it returns must show
-- ok = true.
