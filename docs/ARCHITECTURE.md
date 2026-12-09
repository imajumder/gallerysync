# Architecture

Three parts, one wire contract: the Android app (producer), the Windows tray app
(consumer), and a Supabase project the user owns. Both apps implement
`PROTOCOL.md`, not each other; `shared/testvectors/` is the executable version of
that document and all three implementations (Node harness, .NET, Kotlin) replay
it.

```
Android app ──upload──▶ Supabase Storage (private bucket)
     │                          ▲
     └──insert row──▶ Postgres 'photos' table ◀──poll── Windows tray app
```

## Protocol in one paragraph

A photo is identified by the SHA-256 of its bytes, and its object key is a pure
function of owner, hash and mime type. The producer creates the row *before* the
bytes exist (`pending`), uploads them, then marks the row `uploaded`. The
consumer downloads, hashes while writing a `.part` file, renames it atomically,
re-hashes the final file, marks `downloaded`, deletes the object, and marks
`purged`. `purged` rows are tombstones, so a phone that still has the photo in
its queue learns "done" instead of re-uploading. Every state change is a
compare-and-set and every step is idempotent: killing either process at any line
is repaired by the next run, with no resume code path.

## Android app (`android/`)

Kotlin + Jetpack Compose (Material 3), WorkManager, Room, OkHttp and
kotlinx.serialization. No Play Services and no analytics: the only network code
is the app's own thin REST/Storage client.

### Permissions and media access (researched against Android 13–17 rules)

| Android | Media permission | Behaviour |
| --- | --- | --- |
| 26–28 | `READ_EXTERNAL_STORAGE` | Read the library; `IS_PENDING`/`IS_TRASHED` columns do not exist yet, so the provider only publishes complete rows. |
| 29–32 | `READ_EXTERNAL_STORAGE` | `IS_PENDING = 0` is filtered in the query. |
| 33 | `READ_MEDIA_IMAGES` | The photo library, one dialog. |
| 34+ | `READ_MEDIA_IMAGES` or `READ_MEDIA_VISUAL_USER_SELECTED` | The user may grant **Selected photos**. The app treats that as a smaller library, warns that later camera shots are invisible to it, and offers a way back to app settings rather than pretending the rest will arrive. |

The app requests **Allow all** and explains why, because a background sync app
cannot re-pick photos every time the camera writes one. It degrades to the
selection instead of failing. `POST_NOTIFICATIONS` (33+) is asked for at the
same time; refusing it only silences the quota/pause notices. `CAMERA` is asked
for only when the pairing QR scanner is opened.

### Background work

- WorkManager periodic work has a **15-minute floor**, so it is the safety net,
  not the trigger. A `ContentObserver` on `MediaStore.Images` is the fast path;
  it debounces one save's several callbacks into one run.
- No long-lived foreground service: `dataSync` services are capped at 6 h per
  24 h for targetSdk 35+, and uploads here are per-photo WorkManager jobs. A
  burst is drained by a bounded budget inside one run instead.
- Constraints follow the brief: network required, `UNMETERED` when "Wi-Fi only"
  is on, battery-not-low always, charging only when asked. A run deferred by a
  constraint is retried by WorkManager when it is satisfied - nothing is lost,
  because the photo stays in MediaStore until the watermark moves past it.
- OEM battery killers (Samsung, Xiaomi, Oppo, Vivo, OnePlus) are the biggest
  reliability risk; onboarding links `dontkillmyapp.com` and the status screen
  keeps a reminder while optimisation is on.

### Capture rules

- Images and videos: the nine MIME types of §2 (DNG is not one of them and is
  skipped with a reason). The Free plan's 50 MiB upload limit still applies, so
  a long video is skipped as too large rather than failing the run.
- `IS_PENDING` and `IS_TRASHED` are filtered in the query, so a half-written
  photo can never be hashed.
- Folder policy: the camera roll always; Screenshots, WhatsApp and Downloads
  opt-in; unclassified folders out (Android 9 and below cannot classify, so
  there everything is in).
- `(date_added, id)` watermark, persisted. On first run the watermark starts at
  the library's newest item unless backfill was requested: setup syncs what is
  taken afterwards, not the whole camera roll by surprise.
- A item that cannot be synced (too large, unsupported type, unreadable) is
  counted as skipped and the watermark moves past it, so it never blocks the
  queue behind it.

### Queue and upload

Room table `queue_photos`, keyed by content hash, mirroring the server row plus
the phone's content URI. Local stages are explicit: `local` (hashed, no server
row yet, so not uploadable), `pending` (row id known, bytes not up), `uploaded`,
then terminal `synced` (the server tombstone was seen) and `skipped` (with a
reason). The uploader:

- re-checks the object's size before every attempt (a crash between upload and
  mark is repaired without re-sending the bytes),
- sends one raw POST at or below 6 MiB and TUS above it (6 MiB chunks, offset
  re-read on resume),
- treats a duplicate as success,
- hands the photo back to the scheduler after capped exponential retries.

The worker does the two halves in one run: repair local rows, capture new
gallery items, upload what is queued. A run with time for only the first half
still leaves the phone able to finish later.

### Credentials and other state

The password and the session tokens are sealed with AES-GCM under a key held in
the Android Keystore; the ciphertext lives in the app's private preferences, so
a backup or debug dump is useless on another device. The publishable key is
public by design and never sealed. The status screen, run log (also exportable),
watermark, setup flags and sync preferences are plain preferences because none
of it is secret.

### Guards

- **Quota:** the bucket usage is the sum of `byte_size` over non-purged rows.
  Warn at 70 %, stop uploading at 90 % of the 1 GB Free limit, notify, and say
  "the laptop has not synced" in plain words.
- **Paused project:** HTTP 540 (or a dead hostname) is classified as
  `E_PROJECT_PAUSED`, never as "offline", with dashboard steps on screen.
- **Keep-alive:** one tiny authenticated query at most every 12 h.
- **Size:** the 50 MiB ceiling is enforced before any network call.

### Pairing

The Windows app shows a QR containing a versioned JSON payload:
`{"v":1,"url":"https://<ref>.supabase.co","key":"sb_publishable_…","email":"…"}`.
The phone scans it with CameraX + zxing-core, fills the fields, and still asks
for the password - a photographed QR is not an account. Both sides validate and
refuse a `sb_secret_` key or an unknown version.

## Windows app (`windows/`)

C# / .NET 10, WPF, a tray-first single-instance daemon with a settings window.
`SyncEngine` is the consumer half of the protocol; `SupabaseClient` is the
REST/Storage client; `ICloudStore` is the seam for a second backend. The
password is sealed with current-user DPAPI; settings live in
`%APPDATA%\GallerySync`. The scheduler runs a sync at start, on resume, on the
configured poll (60 s–1 h, default 5 min) and backs off 5 → 15 → 60 min when the
project is unreachable or paused. The Inno Setup installer is per-user
(`PrivilegesRequired=lowest`), leaves the destination folder and the sealed
credentials alone on uninstall, and stops the tray app before replacing files.

## Tooling

- `tools/loopcheck` - the Phase 1 harness; implements both halves against
  Supabase or a durable local fake and asserts zero residue, including a
  kill-at-every-step matrix.
- `shared/testvectors` - hashing, object keys, transitions, error codes and
  hostile filenames, replayed by Node, .NET and Kotlin tests.
