# Photo sync protocol — version 1

**Status:** frozen for v0.1.0. The phone (Kotlin) and the laptop (C#) implement *this document*, not
each other. Any wire change bumps `PROTOCOL_VERSION`, changes this file, and changes
`shared/testvectors/` in the same commit.

- Backend: Supabase Free, one project per user, one Auth user (the user signs in on both devices).
- Transport: HTTPS + REST (PostgREST + Storage). No SDK, no WebSocket requirement in v1.
- Credentials on each device: project URL + publishable key (`sb_publishable_…`) + the user's own
  session. **No secret key and no service role key is ever used by a client.**
- Store: one table, `public.photos`, plus one private bucket, `photos`.

## 1. Invariants

These outrank any convenience. A change that breaks one is a bug, not a trade-off.

| # | Invariant |
| --- | --- |
| I1 | The phone never deletes or modifies a local photo. Sync is copy-only on the producer side. |
| I2 | The cloud object is deleted **only after** the laptop has re-hashed the bytes it wrote to disk and compared them with `content_hash`. |
| I3 | Every step is idempotent and every state change is a compare-and-set. Killing either process at any point leaves a state that the next run repairs without human help. |
| I4 | A photo is identified by the SHA-256 of its bytes. The object key is a pure function of owner + hash + type — never of time, device or filename. |
| I5 | The row is created *before* the bytes are uploaded, so no object can exist without a row. Orphan rows are visible and repairable; orphan bytes would be invisible. |
| I6 | Rows and objects are readable only by their owner (RLS + owner-folder storage policies). |

## 2. Identity

```
content_hash = sha256(bytes), lowercase hex, 64 chars
mime_type    ∈ image/jpeg | image/png | image/webp | image/heic | image/heif
             | video/mp4 | video/3gpp | video/webm | video/quicktime
ext          = jpg | png | webp | heic | heif | mp4 | 3gp | webm | mov   (from mime_type, always)
object_key   = "{owner_id}/{content_hash[0..1]}/{content_hash}.{ext}"
```

Examples live in `shared/testvectors/keys.json`. Consequences:

- Re-uploading the same photo writes the same object. Retries cannot duplicate storage.
- A phone that lost its queue can re-send everything; `(owner_id, content_hash)` rejects duplicates at
  the database, and the phone treats that as "already handled".
- The filename never enters the key, so no encoding, case-folding or path-traversal problem reaches
  storage. The original name travels as metadata and is re-sanitised on Windows (§8).

`byte_size` is 1 … 52,428,800 (50 MiB, the Free-plan ceiling). Files above it are rejected on the
phone before any network call (`E_TOO_LARGE`).

## 3. State machine

```
            (producer)                (consumer)                 (consumer)
  ∅ ──insert──▶ pending ──upload──▶ uploaded ──verified──▶ downloaded ──deleted──▶ purged
                  │                                                                  ▲
                  └────────── abandoned, 14 days, object absent ─────────────────────┘
```

| From | To | Actor | Precondition |
| --- | --- | --- | --- |
| ∅ | `pending` | producer | hash/size/mime/key valid; no existing row for this `(owner, hash)` |
| `pending` | `uploaded` | producer | the object exists at `object_key` with `byte_size` (a TUS upload at full offset counts) |
| `pending` | `purged` | producer or consumer | row older than 14 days **and** the object is absent; `purged_reason = 'abandoned'` |
| `uploaded` | `downloaded` | consumer | the local file exists, was written atomically, and its hash equals `content_hash` |
| `downloaded` | `purged` | consumer | the object is gone from the bucket; `purged_reason = 'synced'` |
| any non-terminal | same state | either | idempotent re-assert; no-op |
| `purged` | anything | — | denied; tombstones are terminal |

Everything else is denied by `photos_state_guard` in `supabase/setup.sql` (SQLSTATE `22000`) and by
`assertTransition()` in both clients.

**Why `downloaded` exists at all.** It is the durable "I have verified bytes on disk" checkpoint.
Without it, a crash between "file written" and "object deleted" would be indistinguishable from "file
never written", and the safe recovery would be to re-download — correct but expensive. With it, the
laptop can delete the object on resume by re-hashing the local file, spending no egress.

**Tombstones.** A purged row is kept as a tombstone so a phone that still has the photo in its queue
learns "done" instead of re-uploading, and so the laptop can answer "have I seen this?" without the
bucket. Tombstones are pruned after 365 days by `prune_purged_tombstones()`; the delete policy refuses
anything younger than 30 days. 500 MB holds several hundred thousand of them, so pruning is hygiene,
not capacity.

**One consumer in v1.** The protocol survives two laptops (`uploaded → downloaded` is repeatable and
`download_count` records it), but the first laptop to purge deletes the object for the second. v1 is
documented as single-laptop. If multi-laptop ships later, `purged` becomes "verified by every
registered consumer", which is a protocol version bump.

## 4. Session

All requests carry the project's publishable key; authenticated requests also carry the user's JWT.

```
apikey: <project publishable key>          # every request, including /auth/v1
Authorization: Bearer <access_token>       # every /rest and /storage request
```

The publishable key is **not** a JWT and never goes in `Authorization`. Refuse to run if the configured
key is `sb_secret_…` or a JWT whose `role` is `service_role` — that would hand every user's data to
anyone who opens the app's settings.

Sign in (once per device, then refresh):

```http
POST {url}/auth/v1/token?grant_type=password
apikey: <publishable key>
Content-Type: application/json

{"email":"user@example.com","password":"…"}
```
→ `200 {"access_token":"…","refresh_token":"…","expires_in":3600,"user":{"id":"<uuid>"}}`

`user.id` is the `owner_id` used in every key. Refresh with
`POST {url}/auth/v1/token?grant_type=refresh_token` and `{"refresh_token":"…"}`.

A `401` is retried **once** after a refresh; a second `401` is `E_AUTH_INVALID` and the UI asks the
user to sign in again. Tokens live in memory (harness) or platform secure storage (apps) — never in a
log, never in the repo.

## 5. Operations

`{url}` is the project URL. `{id}` is the row uuid.

### 5.1 Create the queue entry (producer)

```http
POST {url}/rest/v1/photos
Prefer: return=representation,resolution=ignore-duplicates
Content-Type: application/json

{"content_hash":"<64 hex>","byte_size":123456,"mime_type":"image/jpeg",
 "object_key":"<owner>/ab/<hash>.jpg","original_filename":"IMG_0001.jpg",
 "captured_at":"2026-12-04T10:15:00Z","device_id":"pixel-8","state":"pending"}
```

→ `201` with `[row]`, or `201 []` when this `(owner, hash)` already exists (duplicate = success path).
A `409`/`23505` means the same thing and must be treated identically.

`owner_id` is filled by the column default `auth.uid()`; a client that sends a different `owner_id` is
rejected by the insert policy.

### 5.2 Upload the bytes (producer)

```http
POST {url}/storage/v1/object/photos/{object_key}
apikey, Authorization
Content-Type: <mime_type>
x-upsert: true
```
Body: the raw bytes. → `200`.

`x-upsert: true` is required and safe *because the key is the content hash*: overwriting writes
identical bytes. For files **> 6 MiB** the phone uses TUS instead
(`POST {url}/storage/v1/upload/resumable`, `PATCH` chunks of 6 MiB, `HEAD` for the offset); the
protocol state is unchanged — the row becomes `uploaded` only when the whole object exists. The laptop
never uploads, so it has no TUS code.

### 5.3 Mark uploaded (producer)

```http
PATCH {url}/rest/v1/photos?id=eq.{id}&state=eq.pending
Prefer: return=representation
Content-Type: application/json

{"state":"uploaded"}
```

→ `200 [row]` on success, `200 []` if the row was no longer `pending` (another attempt already did it —
treat as success, re-read the row). The `state=eq.pending` filter is the compare-and-set; there is no
read-modify-write window.

### 5.4 List work (consumer)

```http
GET {url}/rest/v1/photos?state=eq.uploaded&select=id,content_hash,byte_size,mime_type,object_key,original_filename,captured_at,created_at&order=created_at.asc&limit=20
```

Rows come back oldest first. The laptop loops until the list is empty, then sleeps (poll every 5
minutes, or on a Realtime notification in a later version — polling is the required path).

Repair pass on every wake, before the main list:

```http
GET {url}/rest/v1/photos?state=eq.downloaded&select=…&order=created_at.asc&limit=20
```

### 5.5 Download (consumer)

```http
GET {url}/storage/v1/object/photos/{object_key}
apikey, Authorization
```
→ `200` with the bytes. Private-bucket reads count as uncached egress.

Stream to `{dest}.part`, hash while writing, `fsync`, then rename to the final name. A hash mismatch is
`E_HASH_MISMATCH`: delete the `.part`, retry once, then leave the row `uploaded` and surface an error.
Never mark `downloaded` on a mismatch.

### 5.6 Does the object exist? (consumer)

```http
HEAD {url}/storage/v1/object/photos/{object_key}
```
→ `200` with `content-length`, or `404`/`400` when absent. Used to (a) skip a re-upload after a crash
between "bytes up" and "marked uploaded", (b) decide whether a `downloaded` row still needs deletion,
(c) confirm absence before the abandoned rule. Absence is confirmed with a ranged read
(`GET` + `Range: bytes=0-0`, expecting `404`) when the answer decides a deletion.

### 5.7 Mark downloaded (consumer)

```http
PATCH {url}/rest/v1/photos?id=eq.{id}&state=eq.uploaded
Prefer: return=representation
{"state":"downloaded"}
```

Do this **after** the file is durable and **before** deleting the object. `200 []` means someone else
advanced the row: re-read and continue from its state.

### 5.8 Delete the object (consumer)

```http
DELETE {url}/storage/v1/object/photos/{object_key}
```
→ `200`. `404` means already gone — fine, continue. Only reached after §5.7 succeeded for *this*
download (I2).

### 5.9 Purge (consumer)

```http
PATCH {url}/rest/v1/photos?id=eq.{id}&state=eq.downloaded
Prefer: return=representation
{"state":"purged","purged_reason":"synced"}
```

Server sets `purged_at`. `200 []` means it was already purged.

### 5.10 Keep-alive (producer, twice daily)

```http
GET {url}/rest/v1/photos?select=id&limit=1
```

A real authenticated database request, small enough to be free, often enough to satisfy Supabase's
"a few user requests to the database each day". Not a guarantee from Supabase, so a `540` still has a
first-class screen (§7).

### 5.11 Prune tombstones (either, monthly)

```sql
select public.prune_purged_tombstones(365);
```
via `POST {url}/rest/v1/rpc/prune_purged_tombstones` with `{"retention_days":365}`.

## 6. Ordering and time

- `created_at` / `uploaded_at` / `downloaded_at` / `purged_at` are set by the server (`now()`), so
  clock skew between phone and laptop cannot reorder the queue.
- The laptop works strictly oldest-first and completes one photo at a time. A slow photo holds the
  queue; that is intentional (bounded memory, simple recovery).
- `captured_at` is the *photo's* time and is used only to choose the destination folder and to restore
  the file timestamp. If absent, `created_at` is used.

## 7. Error taxonomy

Every failure maps to one code, one retry decision and one user-facing action. Both clients share this
table; `shared/testvectors/errors.json` is the executable version.

| Code | Trigger | Retry? | Action |
| --- | --- | --- | --- |
| `E_UNREACHABLE` | DNS/connect/timeout (`ENOTFOUND`, `EAI_AGAIN`, `ETIMEDOUT`, …), 502/503/504 without body cues | yes, capped exponential | keep queueing, show "offline"; **test for pause**: a dead hostname may be a paused project |
| `E_PROJECT_PAUSED` | HTTP `540`, or DNS `NXDOMAIN` confirmed by a second probe | yes, slow (15 min → 1 h → 6 h) | dedicated screen: open the dashboard, **Resume project**, then retry |
| `E_AUTH_EXPIRED` | `401` with `JWT expired` / `token is expired` | yes, once after refresh | silent |
| `E_AUTH_INVALID` | `401` otherwise | no | ask the user to sign in again |
| `E_AUTH_MISSING` | `401` "No API key found" / missing header | no | configuration wizard |
| `E_FORBIDDEN` | `403`, SQLSTATE `42501`, RLS message | no | the key belongs to another project, or `setup.sql` was not run |
| `E_CONFLICT` | `409`, SQLSTATE `23505` | no | duplicate: the photo is already queued; treat as success |
| `E_TOO_LARGE` | `413` oversize, or `byte_size > 52428800` locally | no | tell the user which photo and why |
| `E_STORAGE_QUOTA` | `413` storage-limit message | no | pause uploads at 90 %, notify, offer cleanup |
| `E_RATE_LIMITED` | `429`, `Retry-After` | yes, honour the header | invisible |
| `E_NOT_FOUND` | `404` object while `state = uploaded` | no | run the abandoned rule (§3); never delete a row that still has bytes |
| `E_HASH_MISMATCH` | computed ≠ `content_hash` | once, then stop | quarantine the `.part`, keep the row, show the hash |
| `E_STATE` | SQLSTATE `22000`, or `200 []` on a CAS that should have matched | no | re-read the row and continue from its real state |
| `E_SCHEMA` | `PGRST204`/`PGRST205`/`42703`, `23514` (check constraint), `415` (storage MIME), "column/relation does not exist" | no | "run `supabase/setup.sql` or the latest migration" with the version shown |
| `E_SERVER` | `5xx` | yes | invisible, backoff |
| `E_UNKNOWN` | anything else | no | log body (redacted) and show the code |

Backoff: `min(300 s, 1 s × 2^(attempt-1))`, ±20 % jitter, at most 6 attempts inside one work run, then
hand back to the scheduler (WorkManager's 15-minute floor / the laptop's 5-minute poll). A `Retry-After`
header always wins over the computed delay.

**Pause detection.** `540`, or a name that no longer resolves, is *not* "no internet". The client probes
once (`/auth/v1/health` is enough), and if the host is still dead it reports `E_PROJECT_PAUSED` so the
user sees the real cause instead of waiting for a network that will never come back.

## 8. Restoring a filename (consumer)

The object key is opaque; the useful name is `original_filename`, which came from a phone and must be
treated as hostile. Algorithm (vectors: `shared/testvectors/filenames.json`):

1. Take the substring after the last `/` or `\`.
2. Remove control characters and `< > : " / \ | ? *`.
3. Collapse runs of whitespace to one space; trim spaces/dots from both ends.
4. Split off the last `.`-extension; **the extension is always derived from `mime_type`**, not trusted
   from the name (so `IMG.HEIC` becomes `IMG.heic` and a mislabelled `.png` is corrected).
5. Trim trailing dots/spaces from the stem; if it is a Windows device name (`CON`, `PRN`, `AUX`, `NUL`,
   `COM1`–`COM9`, `LPT1`–`LPT9`, any case), prefix `_`.
6. Truncate the stem so the whole name is ≤ 120 characters.
7. If the stem is empty, use `photo-{content_hash[0..7]}`.

Destination: `{root}\{yyyy}\{MM}\` from `captured_at` (local time) else `created_at`, then the file's
timestamps are set to `captured_at`, else `created_at`. If the name exists with the same hash, the write
is skipped (idempotent). If it exists with a different hash, the new file becomes `name (2).ext`.
Existing files are never overwritten.

## 9. What the harness proves

`tools/loopcheck` implements this document twice: against Supabase (`--target live`) and against a
durable local fake that enforces the same rules (`--target sim`, no credentials). It produces photos,
runs the producer and consumer halves, and asserts **zero residue**: no object in the bucket, no row in
`pending`/`uploaded`/`downloaded`, a `purged` tombstone per photo, and a local file whose hash matches.

```
node --test tools/loopcheck/test/protocol.test.mjs   # vectors: hashing, keys, transitions, errors, names
node tools/loopcheck/index.mjs --target sim       # two cycles, zero residue
node tools/loopcheck/index.mjs --kill-each        # kill at each step, then resume, for every step
```

`--kill-each` is the point: it terminates the process at every crash window in §3 and requires the
resumed run to finish with zero residue, without any special "resume" code path — idempotency is the
recovery mechanism.

## 10. Versioning

`PROTOCOL_VERSION` is stamped in `public.schema_version` and checked by both clients at start-up.
Version 2 adds the video MIME types (§2); version 1 projects run
`supabase/migrations/0002_video_support.sql` first.
A client that does not recognise the server's version stops with `E_SCHEMA` and names the required
`setup.sql`, rather than guessing at a changed wire format.
