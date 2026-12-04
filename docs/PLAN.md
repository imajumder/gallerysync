# Plan (one page)

Goal: phone uploads a new photo to the user's own Supabase project; the laptop pulls it, verifies SHA-256, writes it into a folder it owns, and only then deletes the cloud copy. Free, no card, MIT, two installables from GitHub Releases.

## Stack (pinned)

| Layer | Choice | Version | Note |
| --- | --- | --- | --- |
| Android | Kotlin + Jetpack Compose (Material 3) | Kotlin 2.5.0, Compose BOM 2026.11.01, Material3 1.5.0 | compileSdk/targetSdk 37, minSdk 26 |
| Android libs | WorkManager, Room, OkHttp, kotlinx.serialization, CameraX + zxing-core (QR) | WorkManager 2.12.0, Room 2.8.5 | No Play Services, no analytics SDK |
| Android cloud | Thin HTTP client over Supabase REST/Storage (not supabase-kt) | — | Short dependency list; TUS for > 6 MB |
| Windows | C# / WPF tray app, self-contained | .NET 10 LTS (`net10.0-windows`) | .NET 8 is EOL since 2026-11-10 |
| Windows libs | System.Text.Json, HttpClient, ProtectedData (DPAPI), QRCoder (MIT) | QRCoder 1.6.x | Credential Manager via P/Invoke, no package |
| Installer | Inno Setup, per-user (`PrivilegesRequired=lowest`) | 7.1.1 | Unsigned v0.1.0, SignPath later |
| Backend | Supabase Free: Postgres + private Storage + Auth + Realtime | — | publishable key only, RLS on `auth.uid()` |
| CI | GitHub Actions on public repo; `v*` tag → APK + installer + SHA256SUMS | — | Keystore in secrets |

**Pinning note — Compose BOM vs Kotlin.** The Compose BOM pins the Compose *library* artifacts only (`androidx.compose.*`, Material3); it deliberately does **not** contain the Compose compiler. Since Kotlin 2.0 the compiler lives in the Kotlin repository and is applied as the `org.jetbrains.kotlin.plugin.compose` Gradle plugin, whose version must equal the Kotlin version — so `2.5.0` here, referenced from the same `kotlin` version-catalog entry, never from the BOM line. There is no BOM↔Kotlin compatibility matrix to resolve: bumping Kotlin means bumping that plugin to the same version and nothing else, and the BOM can move independently (`2026.11.01`). Artifacts the BOM does not manage (`activity-compose`, `lifecycle-runtime-compose`, `androidx.work`, `androidx.room`, `androidx.camera`, `com.google.zxing:core`) always carry explicit versions. Source: <https://developer.android.com/develop/ui/compose/bom> ("Why isn't the Compose Compiler library included in the BOM?").

Both platforms implement one `CloudStore` interface (`listPending`, `download`, `delete`, `usage`, `signIn`, `keepAlive`) so a second backend is additive.

## Phases and gates

**Phase 0 — research and decisions (this gate).** `docs/PROVIDER_DECISION.md`, this plan, brief committed. *Exit: owner approves the six deviations and the stack.*

**Phase 1 — backend and protocol.** `supabase/setup.sql` (idempotent: table, indexes, RLS, private bucket, storage policies, `schema_version`), `supabase/verify.sql`, `docs/PROTOCOL.md` (state machine, wire formats, error taxonomy, tombstone rule), shared test vectors in `shared/testvectors/`, and a console harness (`tools/loopcheck`) that proves upload → list → download → verify → delete → purge against a real project and against local Supabase. *Exit: loop runs twice in a row with zero residue, and a killed process resumes.*

**Phase 2 — Windows app.** Tray app, single instance, per-user autostart, resumable `.part` downloads, atomic move, timestamp restore, re-hash, then delete; wizard steps 1–7 with live validation and the upload/download/delete round trip; Inno Setup script; update check against GitHub Releases. *Exit: a photo in the cloud lands byte-identical on disk and the object disappears; uninstall never touches the destination folder.*

**Phase 3 — Android app.** Onboarding (permissions incl. "Allow all" rationale, battery exemption with OEM links, QR scan, test photo), content-URI trigger + periodic safety net + watermark, Room queue, TUS uploads, quota/pause/size guards, status screen, exportable log. *Exit: a new camera photo reaches the cloud within a minute on a real device with the app backgrounded.*

**Phase 4 — hardening.** Work through `docs/TEST_PLAN.md` (airplane mode, mid-upload kill, laptop sleep, duplicate photo, 51 MB file, quota 90%, paused project 540, expired token, name collision, 100-photo burst, 7-day offline) plus the five invariants as automated tests. *Exit: every row passes or is documented as a known limitation.*

**Phase 5 — CI/CD, docs, v0.1.0.** Workflows, Dependabot, secret scanning, README/SETUP/TROUBLESHOOTING/ARCHITECTURE/SECURITY/PRIVACY/CONTRIBUTING/CODE_OF_CONDUCT/ACCEPTANCE, templates, tag → Release with APK, installer, checksums and notes. *Exit: a stranger's 15-minute setup succeeds following only the README.*

## Top risks

1. **OEM background killing** (Xiaomi/Oppo/Vivo/Samsung/OnePlus) — the app can be correct and still never upload. Mitigation: WorkManager + battery-exemption onboarding + an honest status screen showing "last successful sync".
2. **Supabase Free pausing** — a phone that uploads daily keeps the project awake, but a laptop-only user after a holiday can find 540. Mitigation: twice-daily keep-alive, 540 screen with dashboard steps, restore instructions in TROUBLESHOOTING.
3. **1 GB buffer overflow** — 1 GB is ~250–400 photos; a laptop left off for two weeks fills it. Mitigation: 70/90% guards, pause-and-notify, and a UI that says plainly "laptop has not synced".
4. **Idempotency across two devices with no server of ours** — every step must be safe to repeat; a bug here means a deleted cloud copy with no local copy. Mitigation: delete only after on-disk re-hash, tombstones, and tests that kill the process at each step.
5. **Android platform drift (API 37)** — certificate transparency default-on and per-OEM permission dialogs can break uploads or full-library access at release time. Mitigation: test on a real API 37 device before tagging, and pin the SDK/toolchain.

Also tracked but lower: unsigned-binary SmartScreen friction; Inno Setup licence nuance; Realtime's Phoenix protocol is the one piece of custom networking with no HTTP fallback if it misbehaves (poll every 5 min covers it).

## Open questions for the owner

Answered in the gate reply — see the "blocking questions" section of the Phase 0 message: app name/package id, repo owner, APK signing-key custody, whether "Allow all" refusal should sync-selected-photos or hard-stop, and whether v1 ships a Windows tray icon asset set or a placeholder.
