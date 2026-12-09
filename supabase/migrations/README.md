# Migrations

`../setup.sql` is the canonical, idempotent install script for the **current schema**
(version 2: photos and videos). A project installed before version 2 runs
`0002_video_support.sql` once. A user sets the
project up by pasting it into the SQL editor once; running it again is a no-op.

Changes after v1 land here as numbered, idempotent files:

```
migrations/
  0001_setup.sql          # (this version: the file is ../setup.sql)
  0002_add_column_x.sql   # each file: guarded DDL + a schema_version bump
```

Rules, so that an upgrade is as safe as the first install:

1. **Idempotent.** `create table if not exists`, `add column if not exists`, `drop ... if exists`
   before `create`, `create or replace function`. A half-applied migration must be re-runnable.
2. **Bump `schema_version` in the same file.** Clients refuse to run against a version they do not
   know (`E_SCHEMA` in `docs/PROTOCOL.md`) rather than guessing.
3. **Never drop or retype a column in one step.** Add, backfill, switch the client, drop in a later
   release — a phone can be weeks behind.
4. **Change the protocol document and the shared test vectors in the same commit** as the wire
   change. `docs/PROTOCOL.md` is the source of truth; `shared/testvectors/` is how both clients are
   held to it.
5. **Run `../verify.sql` afterwards** and record the result in the release notes.

There is no cross-version data migration to write for v1: nothing exists before it.
