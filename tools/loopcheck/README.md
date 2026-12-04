# loopcheck

The Phase 1 proof that `docs/PROTOCOL.md` is implementable and crash-safe. It is a console client with
two halves — producer (phone) and consumer (laptop) — and one assertion: **the loop leaves nothing
behind**.

Zero dependencies. Node 20+ or Bun; nothing to install.

```
node tools/loopcheck/index.mjs               # sim target, 2 cycles, 7 photos each
node tools/loopcheck/index.mjs --kill-each   # kill at every step, then resume
node --test tools/loopcheck/test/protocol.test.mjs   # shared test vectors
```

## What "zero residue" means

After every cycle:

- no object in the bucket for any planned photo (`HEAD` is 404),
- no row in `pending`, `uploaded` or `downloaded`,
- a `purged` tombstone per photo,
- a local file in `outbox/` whose SHA-256 equals the photo's `content_hash`.

## Targets

| `--target` | Backend | Credentials |
| --- | --- | --- |
| `sim` (default) | Durable local fake of Supabase: same RLS-by-owner, unique `(owner, hash)`, state guard, 50 MiB cap, fsynced writes | none |
| `live` | A real Supabase project with `supabase/setup.sql` applied | `SUPABASE_URL`, `SUPABASE_PUBLISHABLE_KEY` (or `SUPABASE_ANON_KEY`), `SUPABASE_EMAIL`, `SUPABASE_PASSWORD` |
| `local` | `supabase start` on `http://127.0.0.1:54321` | as `live`, plus `SUPABASE_LOCAL_ANON_KEY` if the CLI prints one |

The fake is not a pushover: it rejects illegal transitions, hides other owners' rows, refuses a key
that is not under the caller's folder, and refuses a second row for the same content. What it cannot
prove is the server side — RLS policies, storage policies and the SQL itself are only exercised by a
live run. Use `supabase/verify.sql` and a live cycle before trusting a project.

Local secrets come from the environment only. Nothing is written to disk, printed, or committed;
`.gitignore` covers `.env`.

The fake signs up on first use (`owner@loopcheck.invalid`), so `sim` needs no setup. A live project
needs a confirmed user, created once in the dashboard (Authentication → Users → Add user).

## Crash matrix

`--kill-each` uses `process.exit(137)` as a power cut: no cleanup, no `finally`, nothing flushed after
the call. Every write the harness depends on is fsynced *before* the kill point, so a run that survives
proves durability rather than luck.

```
kill/resume matrix — target=sim, 7 photos per crash window
  ok   after-insert          killed=yes  resumed=yes
  ok   after-upload-bytes    killed=yes  resumed=yes
  ok   after-mark-uploaded   killed=yes  resumed=yes
  ok   after-download        killed=yes  resumed=yes
  ok   after-verify          killed=yes  resumed=yes
  ok   after-write-file      killed=yes  resumed=yes
  ok   after-mark-downloaded killed=yes  resumed=yes
  ok   after-delete-object   killed=yes  resumed=yes
  8/8 crash windows recovered with zero residue
```

There is no resume code path. The second run re-reads `plan.json`, asks the store what state each photo
is really in, and continues — which is exactly what the phone and the laptop do after a reboot.

## Layout

```
index.mjs              CLI: production, consumption, residue check, crash matrix
lib/protocol.mjs       hashing, object keys, transitions, filename rules, error codes
lib/journal.mjs        fsynced journal + atomic JSON/state writes
lib/store-sim.mjs      durable local backend that enforces the protocol
lib/store-supabase.mjs REST/Storage reference client (no SDK)
test/protocol.test.mjs shared vectors + store-rule tests
```

`state.json` records where each photo's local copy landed, because the consumer must be able to find
it again after a crash. The Windows app keeps the same information in its own database; the phone keeps
its queue in Room.
