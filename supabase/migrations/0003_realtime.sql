-- ============================================================================
--  0003 - stream photos changes to the Windows app (schema version 3)
--
--  For an EXISTING project: Supabase Dashboard -> SQL Editor -> paste -> Run.
--  Idempotent. This is not a wire change (the protocol stays v2); it enables
--  Realtime delivery for the photos table, which the tray subscribes to.
--
--  Without this, the subscription joins but no postgres_changes event is ever
--  sent, and the laptop still works - just on its five-minute poll.
-- ============================================================================

begin;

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

insert into public.schema_version (id, version)
values (1, 3)
on conflict (id) do update
  set version    = greatest(public.schema_version.version, excluded.version),
      applied_at = now();

commit;

-- Afterwards run supabase/verify.sql: every row must report ok = true.
