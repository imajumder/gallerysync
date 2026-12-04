# PROJECT BRIEF — Free, Open-Source Android → Windows Photo Sync

> This file is the product owner's master prompt, stored verbatim so any agent session can re-read it.
> Free-tier facts were checked in December 2026; the agent must re-verify them (see `PROVIDER_DECISION.md`).

## ROLE

You are a senior engineer covering Android (Kotlin), Windows desktop (.NET), Postgres/Supabase, CI/CD and technical writing. I am the product owner. Build, end to end, the free open-source photo sync tool described below. Work in phases (section 12), keep the code small and boring, and stop for my approval at each phase gate.

## 1. Goal

When a new photo is saved on my Android phone, the phone app uploads it to a cloud backend. When my Windows laptop is switched on (or wakes, or regains internet), the Windows app downloads every pending photo into a local folder, verifies each file, and only then deletes the cloud copy. The cloud is a temporary buffer, not an archive.

The project is published as a public GitHub repo. Anyone must be able to download two installers (an APK and a Windows installer) from GitHub Releases, create their own free backend account in about 15 minutes, and use it. There is no server run by me and no shared account.

## 2. Hard requirements

1. Free for everyone: no paid service and no credit card at any step, for end users or for me. If a service asks for a card, it is out.
2. Bring-your-own-backend: each user creates their own account and project. No keys of mine in the repo, the apps or CI.
3. Two installables: a signed APK (sideload) and a per-user Windows installer (.exe), built by GitHub Actions and attached to a GitHub Release.
4. Safety invariants (section 4): the phone app never deletes or modifies local photos, and the cloud copy is deleted only after the laptop has verified its local copy.
5. Privacy: no analytics, no telemetry, no third-party SDKs that phone home. State this in PRIVACY.md.
6. License MIT. All dependencies must be permissively licensed.
7. Setup is guided inside the apps (a wizard), not just a long README.

## 3. Backend decision (already researched; do not reopen unless Phase 0 contradicts it)

| Option | Verdict |
| --- | --- |
| Firebase Cloud Storage | Excluded. It requires the Blaze plan, which needs a billing account with a payment method. |
| Supabase Free | Chosen default. Postgres + private Storage + Auth + Realtime, no card. Limits to design around: 1 GB file storage, 500 MB database, 5 GB egress per month, 50 MB max upload, 2 active projects per organization, and projects auto-pause after 1 week of inactivity. |
| Backblaze B2 | Not the default. 10 GB free and card-free sign-up, but free downloads are capped at 3x your average stored data. This app keeps storage near zero (delete after download), so the allowance would be tiny and any overage is billed. |
| Cloudflare R2 | Optional second backend only. 10 GB free and no egress fees, but sources disagree on whether a card is needed at sign-up. Verify before adding. |

Phase 0 task: re-check each limit on the providers' official pricing and docs pages (they change), and write docs/PROVIDER_DECISION.md with links and dates. If Supabase has changed in a way that breaks the no-card assumption or the limits above, stop and tell me before continuing.

Design consequences you must implement:

- All cloud access goes through a small CloudStore interface on both platforms, so a second backend can be added later without touching sync logic.
- Quota guard: track bytes held in the bucket. Warn at 70% and pause uploads at 90% of 1 GB, with a clear notification (for example: laptop has not synced, cloud buffer almost full).
- Egress awareness: the Windows app shows this month's downloaded bytes against the 5 GB limit.
- Size guard: skip files above 50 MB and list them as skipped: too large (relevant for videos and RAW).
- Keep-alive: the phone app makes a tiny authenticated request at least every 3 days so the project is not paused. Detect the project-paused error and show a screen explaining how to restore it from the Supabase dashboard. Verify what Supabase counts as activity and document it.

## 4. Architecture and sync protocol

```
Android app ──upload──▶ Supabase Storage (private bucket)
     │                          ▲
     └──insert row──▶ Postgres 'photos' table ◀──poll / realtime── Windows tray app
```

Windows: download ▶ verify SHA-256 ▶ move into folder ▶ re-verify ▶ mark ▶ delete cloud object

Stack defaults (change only with a written reason):

- Android: Kotlin, Jetpack Compose (Material 3), WorkManager, Room, minSdk 26, targetSdk = current stable.
- Windows: C# / .NET 8 (WPF + tray icon), self-contained, per-user install with Inno Setup.
- Backend access: plain HTTPS/REST to Supabase. Use official client libraries only if they are actively maintained; otherwise a thin HTTP client.
- docs/PROTOCOL.md is the single source of truth for the data model and state machine. Both apps implement it and share test vectors.

Photo identity is the SHA-256 of the file bytes. Storage path: `photos/<user_id>/<sha256>.<ext>`.

Table `photos`: id (uuid), sha256 (unique per user), original_name, mime, size_bytes, taken_at, source_device_id, status, storage_path, created_at, uploaded_at, downloaded_at, downloaded_by_device_id.

Status flow: `pending → uploaded → downloaded → purged`. A tiny purged row (hash only) is kept as a tombstone so the phone never re-uploads a photo the laptop already received.

Phone flow: detect new image → skip if still being written → hash → insert row (a unique-conflict means already known, skip) → upload (resumable where supported) → set uploaded.

Laptop flow: list rows with status uploaded → download to a `.part` file in a temp folder on the same drive → verify size and SHA-256 → atomic move into the destination → set file times from taken_at → re-hash the final file on disk → set downloaded → delete the storage object → set purged.

Invariants (write a test for each):

1. The phone app never deletes, moves or edits local media. It requests read-only permissions.
2. A cloud object is deleted only after the final file on disk re-hashes to the recorded SHA-256.
3. Every step is idempotent and resumable: killing either app at any line must not lose, duplicate or corrupt a photo.
4. The same photo produces one file on the laptop (dedupe by hash), even if it is sent twice.
5. No secrets, and no URLs containing tokens, in logs or in the repo.

Failure cases to handle explicitly: offline, upload cut mid-way, laptop sleeps mid-download, hash mismatch (retry up to 3 times, then quarantine and surface an error; never delete), disk full, filename collision (keep both, suffix with the first 8 hash characters), token expiry, quota full, paused project, clock skew, a burst of 100 photos.

## 5. Security model

- Setup creates one Supabase Auth user (email + password) that both apps sign in with. Row Level Security and Storage policies restrict every row and object to `auth.uid()`. The bucket is private.
- The apps hold only the project URL and the publishable (anon) key that the user enters. Never the service_role key, and the wizard warns the user not to paste it.
- The setup guide tells the user to disable public sign-ups in Supabase after creating their account.
- Store tokens in Android Keystore-backed storage and in Windows Credential Manager/DPAPI.
- Pairing: the Windows wizard shows a QR code holding the project URL, publishable key and email. The phone scans it and the user types the password.
- Stretch (v1.1; design the file format for it now): optional client-side AES-256-GCM encryption with a key carried in the pairing QR, so the cloud provider only ever sees ciphertext.

## 6. Android app

- Detection: WorkManager with a MediaStore content-URI trigger for images, plus a periodic safety-net scan, because content observers miss events when the process is killed. Track a watermark (MediaStore ID / DATE_ADDED). By default only photos taken after setup sync; offer an optional backfill with a date range.
- Research the current Android 13 to 16 rules for media permissions, partial photo access (require Allow all and explain why), notifications, and background/foreground-service limits. Pick the least intrusive approach that is still reliable and document it in ARCHITECTURE.md.
- Ignore items still being written (IS_PENDING), trashed items and duplicates. Default folder: Camera. Toggles for Screenshots, WhatsApp and Downloads. Formats: JPG, PNG, WebP, HEIC/HEIF, DNG. Videos off by default.
- Settings: Wi-Fi only (default on), battery not low, optional only while charging. Exponential backoff on failures.
- Onboarding: permissions; battery-optimization exemption with OEM-specific guidance (Xiaomi, Oppo, Vivo, Samsung and OnePlus kill background jobs aggressively; link to dontkillmyapp.com); QR scan; a test photo.
- Status screen: counts (pending, uploaded, synced, skipped, failed), last sync time, cloud storage used, plain-language errors, a Sync now button, and an exportable log.
- Distribution: no Play Store (it costs money). Signed APK via GitHub Releases; the README explains installing from unknown sources.

## 7. Windows app

- Tray app, single instance, optional start at login (per-user Run key, on by default), no admin rights.
- Triggers: app start, resume from sleep, network becomes available, a Realtime subscription while running, and a fallback poll every 5 minutes.
- Settings: destination folder (default Pictures/PhoneSync), layout (flat or Year/Month), concurrency 2 to 3, summary toasts rather than one toast per photo.
- Set the file modified and created times from taken_at.
- Setup wizard: 1) open Supabase sign-up (button); 2) create a project; 3) copy the generated SQL and run it in the Supabase SQL editor (copy button); 4) paste Project URL and publishable key (validate live); 5) create your account or sign in; 6) Verify setup (checks schema, RLS, bucket, and does an upload/download/delete round trip with a test file); 7) show the pairing QR.
- Installer: Inno Setup, per-user, clean uninstall (never deletes downloaded photos), in-place upgrade. Unsigned binaries trigger Windows SmartScreen, so document the More info → Run anyway steps, and evaluate free code signing for open-source projects (for example SignPath Foundation) as an optional step.
- Update check: query GitHub Releases for a newer version and show a notification. No silent auto-update in v1.

## 8. Backend deliverables

- supabase/setup.sql: idempotent. Creates the table, indexes, RLS policies, the private bucket named `photos`, storage policies, and a schema_version table.
- supabase/verify.sql (or an in-app check) and supabase/migrations/ for future changes.
- A way to compute cloud usage: the sum of size_bytes over rows that are not purged.

## 9. Repository, CI/CD and docs

Layout: /android, /windows, /supabase, /docs, /.github.

GitHub Actions (free for public repos): build and test on every pull request. On a tag matching `v*`, build the signed APK (keystore stored in GitHub Secrets) and the Windows installer, generate SHA-256 checksums, and publish a Release with notes. Enable Dependabot and secret scanning, and pin versions.

Docs: README (what it does, 60-second overview, download links, 15-minute setup, FAQ, screenshot placeholders), docs/SETUP.md (step by step, with the exact Supabase dashboard clicks), TROUBLESHOOTING.md (paused project, battery killers, SmartScreen, quota), ARCHITECTURE.md, PROTOCOL.md, SECURITY.md, PRIVACY.md, CONTRIBUTING.md, CODE_OF_CONDUCT.md, issue and PR templates, LICENSE.

## 10. Testing

- Unit tests for the state machine and hashing, using shared test vectors.
- Integration tests against a local Supabase (Supabase CLI + Docker). No real accounts in CI.
- Manual checklist in docs/TEST_PLAN.md: airplane mode; kill the app mid-upload; laptop sleeps mid-download; same photo twice; a file over 50 MB; quota at 90%; paused project; expired token; filename collision; a burst of 100 photos; a photo taken while the laptop stays off for 7 days.
- Guiding rule: a failure may delay a photo, but must never lose it.

## 11. Out of scope for v1

iOS, macOS/Linux, bidirectional sync, albums or face features, a web UI, multiple phones or laptops (but include device_id columns so it can come later), end-to-end encryption (stretch goal), and videos by default.

## 12. How to work with me

- Phase 0, research and decisions: verify the free-tier facts, Android background rules and the stack; write PROVIDER_DECISION.md and a one-page plan. Stop for approval.
- Phase 1, backend and protocol: setup.sql, PROTOCOL.md, and a small CLI/test harness that proves the full upload → download → verify → delete loop.
- Phase 2, Windows app, including wizard and installer.
- Phase 3, Android app, including onboarding and pairing.
- Phase 4, end-to-end hardening against the test plan.
- Phase 5, CI/CD, docs and the v0.1.0 release.

At each gate: summarize what was built, list deviations and open risks, show test results, and wait for my go-ahead. Ask any blocking questions in one batch up front, not one at a time. Prefer well-maintained libraries, pin versions, keep the dependency list short, explain trade-offs in a sentence or two, and do not pad.

## 13. Definition of done

A stranger with no cloud experience can: download the APK and the installer from Releases; follow the README; finish setup in about 15 minutes without entering a card; take a photo on the phone; switch on the laptop; and find the photo, byte-identical, in the destination folder with the cloud copy gone. Ship docs/ACCEPTANCE.md containing that scenario as a checklist.
