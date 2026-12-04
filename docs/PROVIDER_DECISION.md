# Provider decision (Phase 0)

Checked **2026-12-04** against the providers' own pricing and docs pages. Re-verify at each release; these numbers move.

## Summary

| Option | Verdict | Why |
| --- | --- | --- |
| Supabase Free | **Chosen (unchanged)** | No card, Postgres + private Storage + Auth + Realtime, limits still workable for a buffer that empties. |
| Firebase Cloud Storage | **Excluded (re-confirmed)** | Since February 2026 Cloud Storage requires the Blaze plan, i.e. a Cloud Billing account with a payment method; Spark buckets return 402/403. |
| Backblaze B2 | **Not default (re-confirmed)** | 10 GB always free and card-free sign-up, but free egress is only 3× *average stored* bytes (byte-hours). A buffer that empties has almost no allowance, so real download volume is billed at $0.01/GB. |
| Cloudflare R2 | **Excluded for v1 (was "optional")** | 10 GB-month and free egress, but enabling R2 requires an R2 subscription checkout with a payment method on file, even inside the free allowance. Fails requirement 1. |

Nothing found in Phase 0 contradicts the brief's backend choice. Six *implementation* facts changed (keys, pause interval, egress accounting, .NET version, Android API level, installer version) — see "Deviations" at the end.

## Other providers (re-checked 2026-12-04)

**Firebase Cloud Storage — excluded.** Firebase's own FAQ (page updated 2026-12-03) states Cloud Storage for Firebase "now requires projects to be on the pay-as-you-go Blaze pricing plan", including default buckets, and that Spark projects get `402`/`403` on bucket calls; no-cost usage exists *inside* Blaze, but Blaze needs a Cloud Billing account with a payment method. <https://firebase.google.com/docs/storage/faqs-storage-changes-announced-sept-2024>

**Backblaze B2 — still not the default.** First 10 GB of storage always free, no card at sign-up ("No credit card required" on the sign-up page), first 2,500 Class D calls/day free, and egress free up to **3× average monthly stored data**, calculated on byte-hours, then $0.01/GB. Because this app's whole design keeps the bucket near empty, the multiplier yields a near-zero monthly allowance — the exact failure mode the brief predicted. <https://www.backblaze.com/cloud-storage/pricing>, <https://www.backblaze.com/pricing.md>

**Cloudflare R2 — now positively excluded for v1.** 10 GB-month storage, 1 M Class A / 10 M Class B ops, egress free on every plan. But R2 must be enabled through a dashboard checkout whose billing profile needs a valid payment method (card, PayPal or wallet), and Cloudflare's community reports the dialog cannot be bypassed. That is a card requirement in practice, which requirement 1 forbids, so R2 does **not** become the "optional second backend" until that changes or a card-free alternative appears. <https://developers.cloudflare.com/r2/pricing>, <https://developers.cloudflare.com/billing/understand/billing-policy/>, <https://community.cloudflare.com/t/why-using-r2-free-tier-involves-giving-card-info/945179>

Net result: **no card-free object-storage alternative to Supabase is available today**, which strengthens rather than weakens the original choice — but it also means the `CloudStore` abstraction cannot be exercised against a second real backend in v1.

## Supabase Free — verified limits

Source: <https://supabase.com/pricing> and the linked docs pages (all read 2026-12-04).

| Limit | Value | Design consequence |
| --- | --- | --- |
| Price / card | $0, no payment method | Requirement 1 satisfied. |
| Database | 500 MB per project | Tombstones are tiny (hash + a few columns). Add a pruning job for purged rows older than 12 months; not needed at launch. |
| File storage | 1 GB | Quota guard: warn 70%, pause uploads 90% (per brief). |
| Egress (uncached) | 5 GB/month | Photo downloads are authenticated private-bucket reads → uncached. 5 GB ≈ 1,500–2,500 photos/month. |
| Cached egress | 5 GB/month | Storage/CDN cache hits only; a private bucket read by our two clients will rarely hit it. Separate quota, not additive for our traffic. |
| Max upload | 50 MB on Free (global limit cannot exceed it) | Matches the brief's size guard. Set the bucket limit to 50 MB explicitly. |
| Active projects | 2 per owner/admin (paused ones don't count) | Documented in SETUP.md: pause an old project if the limit is hit. |
| Pausing | Free projects paused after ~7 days of *low database activity*; email warning ~1 week before; restore from dashboard, **1-year** restore window | Keep-alive + a dedicated "project paused" screen. |
| Auth MAU | 50,000 | Irrelevant (one user). |
| Realtime | 200 concurrent connections, 2 M messages/month, 100 msg/s, 256 KB payload | One Windows client subscribing to `photos` is far inside the limits. |
| API requests | Unlimited | 5-minute poll costs nothing in request terms, only tiny egress. |

Docs: [pricing](https://supabase.com/pricing), [billing/quotas](https://supabase.com/docs/guides/platform/billing-on-supabase), [egress & cached egress](https://supabase.com/docs/guides/platform/manage-your-usage/egress), [upload file limits](https://supabase.com/docs/guides/storage/uploads/file-limits), [free project pausing](https://supabase.com/docs/guides/platform/free-project-pausing), [Realtime limits](https://supabase.com/docs/guides/realtime/limits).

### What counts as activity (needed for the keep-alive)

- Supabase pauses a Free project that gets **too little *user database* activity over a 7-day window**. Their guidance: "a few user requests to the database each day over the previous week is typically enough", explicitly **not a guarantee**; dashboard visits and real requests from the app both count.
- A paused project answers with **HTTP 540** ("project paused") and its hostname may stop resolving (NXDOMAIN), so the app must treat both 540 and DNS failure as "possibly paused", not as "offline".
- Restore: Dashboard → organization → paused project → **Resume project**; data and config return. Restore window is 1 year, after which only a download remains.

**Decision:** the phone app does a tiny authenticated `select count(*)` (or `HEAD /rest/v1/photos?limit=1`) **twice a day** rather than every 3 days. Three-day spacing is plausibly "too few user queries" under Supabase's wording; twice-daily is the cheapest setting that clearly satisfies it and costs no meaningful data (sub-kilobyte responses).

### API keys — this changed and the brief's wording is stale

- Supabase is **deprecating the legacy `anon` / `service_role` JWT keys by the end of 2026**; the replacement is the **publishable key** `sb_publishable_…` (and `sb_secret_…` for servers).
- New keys are **short strings, not JWTs**, and are sent in the `apikey` header. `Authorization: Bearer` stays reserved for the signed-in user's JWT. Hand-written HTTP clients must not put the publishable key in `Authorization`.
- Docs: <https://supabase.com/docs/guides/getting-started/api-keys> (updated 2026-11-18), <https://supabase.com/docs/guides/getting-started/migrating-to-new-api-keys>.

**Decision:** wizard and QR carry **Project URL + publishable key + email**. The validator accepts `sb_publishable_…` and, for older projects, a legacy `eyJ…` anon key, and rejects anything that looks like a secret key (`sb_secret_…`) or a service-role JWT with a hard, explained error.

### Resumable uploads

Supabase Storage implements **TUS**: create-upload URL, `PATCH` chunks, `HEAD` for the current offset. Notes that affect us: the direct host `<ref>.storage.supabase.co` is recommended for large files; an upload URL lives 24 h; a second concurrent writer to the same URL gets `409`; partial uploads are reaped by Supabase but we still own retry logic. Docs: <https://supabase.com/docs/guides/storage/uploads/resumable-uploads>.

**Decision:** Android uses TUS for files > 6 MB, standard upload below that (the docs' own threshold); Windows only downloads.

### Egress accounting caveat

The org-level egress number is only readable through the Management API with an account token. Shipping that token would break requirement 2 (only URL + publishable key in the apps). **The Windows app therefore reports bytes *it* downloaded this calendar month** as "this month's downloads vs 5 GB", labelled as app-side accounting, not as Supabase's dashboard figure. Anything else would require a credential we must not hold.

## Android platform rules (affects Phase 3)

- **Current stable is Android 17 / API 37** (released 2026-06-16; API 37.1 is QPR1). Play requires target 36+ for new app submissions since 2026-08-31, but we ship a sideload APK, so the brief's "targetSdk = current stable" means **compileSdk 37, targetSdk 37, minSdk 26**. Sources: [uses-sdk API table](https://developer.android.com/guide/topics/manifest/uses-sdk-element), [Android 17 SDK setup](https://developer.android.com/about/versions/17/setup-sdk), [Play target API requirement](https://developer.android.com/google/play/requirements/target-sdk).
- **Media access:** `READ_MEDIA_IMAGES` (API 33+). On API 34+ the system may offer "Select photos" → partial access via `READ_MEDIA_VISUAL_USER_SELECTED`; a background sync app must ask for **Allow all** and explain why, then degrade to "sync only the photos you selected" if refused rather than failing. On API 26–32 use `READ_EXTERNAL_STORAGE` (maxSdkVersion 32). Android 16 pre-selects app-owned media in that dialog — irrelevant to us, we own no media.
- **Background work:** WorkManager periodic work has a **15-minute minimum interval**; content-URI triggers are the recommended way to react to new camera images. **Foreground services of type `dataSync` are capped at 6 hours per 24 h** for targetSdk 35+, with `Service.onTimeout()` mandatory. Consequence: no long-lived `dataSync` service; uploads are per-photo WorkManager jobs, and a large backfill is chunked across work runs instead of one long service.
- **Android 17 specifics to test on device:** app memory limits (we stream-hash, so fine) and **certificate transparency enforced by default** — Supabase's endpoints must chain to CT-logged certificates; verify a real upload before release.
- OEM battery killers: keep the "battery optimization exemption" onboarding step and the dontkillmyapp.com links; it is the single biggest reliability lever on Xiaomi/Oppo/Vivo/Samsung/OnePlus.

## Windows toolchain

- **.NET 8 reached end of support on 2026-11-10**; .NET 10 is the current LTS (supported to 2028-11-14), .NET 11 is STS. Source: [.NET support policy](https://dotnet.microsoft.com/en-us/platform/support/policy/dotnet-core), [.NET 8/9 EOL post](https://devblogs.microsoft.com/dotnet/dotnet-8-9-end-of-support).
  → **Target `net10.0-windows`**, WPF, self-contained `win-x64`. Writing a new app against an EOL runtime would be a security defect at release.
- **Inno Setup 7.1.1** (2026-10-28) is current; `PrivilegesRequired=lowest` gives a per-user install with no UAC prompt, `SignTool` signs Setup + uninstaller + self-copies. Note: since 6.5.0 Inno Setup *asks* commercial users to buy a licence, and its own licence is source-available but not OSI-approved — it is a **build-time tool**, not a linked dependency, and a free MIT project is non-commercial use, so requirement 6 is not violated. If a strict reading is preferred later, NSIS (zlib licence) is the drop-in alternative. Sources: [downloads](https://jrsoftware.org/inno-setup/downloads), [PrivilegesRequired](https://jrsoftware.org/inno-setup/documentation/topic_setup_privilegesrequired.htm), [licence note](https://jrsoftware.org/inno-setup).
- **SignPath Foundation** still signs OSS for free: OV-level certificate issued to *SignPath Foundation* (it appears as publisher), key on their HSM, GitHub Actions integration, manual approval per release. Conditions: OSI licence, no proprietary components, actively maintained, **already released in the form to be signed**, documented download page, published code-signing policy. Acceptance is discretionary — at least one 2026 single-author project reports being declined for lack of public traction. Sources: <https://signpath.org/terms.html>, <https://signpath.org/>, [Microsoft's signing-options page](https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/code-signing-options).
  → v0.1.0 ships **unsigned** with documented SmartScreen steps; we apply to SignPath after the first public release (their eligibility requires an existing release anyway) and wire it in later. No paid certificate.

## Deviations from the brief (all small, all evidence-based)

1. **.NET 8 → .NET 10 LTS** (brief section 4) — .NET 8 went out of support 2026-11-10.
2. **targetSdk 37, not 36** — Android 17 is current stable; Play's 36 floor does not apply to sideload.
3. **"publishable (anon) key" → publishable key `sb_publishable_…`** — anon keys are deprecated by end of 2026; legacy keys still accepted by the validator for old projects.
4. **Keep-alive every 12 h, not every 3 days** — Supabase's own wording ("a few requests a day … typically enough", not guaranteed) makes 3-day spacing risky.
5. **Egress meter is app-side accounting** ("bytes this app downloaded this month"), because the true org number needs a Management API token we must not ship.
6. **Inno Setup 7.1.1 rather than 6.x** — current release, same per-user model; licence caveat recorded above.
