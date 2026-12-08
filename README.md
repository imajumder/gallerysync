# GallerySync

**Your phone's photos, delivered to your laptop - through a backend you own.**

[![CI](https://github.com/imajumder/gallerysync/actions/workflows/ci.yml/badge.svg)](https://github.com/imajumder/gallerysync/actions/workflows/ci.yml)
[![Latest release](https://img.shields.io/github/v/release/imajumder/gallerysync)](https://github.com/imajumder/gallerysync/releases)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

Take a photo on your phone. By the time you open your laptop, it is there - byte for byte, in a folder you chose - and the cloud copy is gone.

GallerySync is a free, open-source bridge between Android and Windows that uses **your own Supabase project** as the hand-off point. Not our server. Not a shared account. Yours.

| Windows | Android |
| --- | --- |
| <img width="1884" height="1096" alt="image" src="https://github.com/user-attachments/assets/e260bb8c-12b3-4351-b202-f02026470657" /><img width="959" height="546" alt="image" src="https://github.com/user-attachments/assets/28ac8d9f-a258-4aee-bff1-dd8fed139c2c" />
 | <img width="923" height="2000" alt="image" src="https://github.com/user-attachments/assets/a9fc01ea-ba8b-43ad-b7ff-49195f31d7fb" />
 

---

## Why this is the safer way to move photos

Most "phone to PC" tools ask you to trust someone else's cloud: your photos sit on a server you cannot see, under terms you did not write, with an account you do not control. GallerySync flips that:

- **You own the service.** You create the Supabase project (free, no credit card) and run one SQL file. The apps talk directly to *your* backend - you can open the Supabase dashboard and see every row and every object for yourself, at any moment.
- **Nothing goes through a server we run.** There is no GallerySync server, no shared account, and no middleman.
- **The cloud is a buffer, not an archive.** A photo's cloud copy is deleted only after your laptop has written it to disk, re-read it, and confirmed its SHA-256 matches. Then the bucket copy is removed.
- **Only the publishable key ships.** The app never uses a service-role or secret key - the kind that would let anyone bypass the database's row-level security. Row-level security and a private storage bucket restrict every row and every object to your signed-in account.
- **No analytics, no telemetry, no third-party SDKs.** The only network traffic is the sync itself and optional background-work scheduling by Android.
- **It is open source (MIT).** You can read exactly what touches your photos - and the sync protocol is documented in [docs/PROTOCOL.md](docs/PROTOCOL.md), with shared test vectors both apps are held to.

Your credentials are sealed where they live: the Android password and session tokens with a key in the **Android Keystore**, the Windows password with **Windows DPAPI**. Nothing secret is ever written in plain text.

---

## What it does

```
Android app ──upload──▶ Supabase Storage (private bucket, yours)
     │                          ▲
     └──insert row──▶ Postgres 'photos' table ◀──poll── Windows tray app
```

The phone uploads a new photo and marks its row `uploaded`. The laptop downloads it, verifies it, writes it, marks it `downloaded`, deletes the object, and marks it `purged` - a tombstone that stops the phone ever re-uploading it.

### On your phone (Android)

- **Automatic capture** of new camera photos - a content trigger for speed, a 15-minute periodic check as the safety net, and a watermark so nothing is missed or sent twice.
- **Read-only by design**: it never deletes, moves or edits anything in your gallery.
- **Full library or "selected photos"** - if Android only granted a subset, the app says so plainly instead of pretending it can see the rest.
- **Resumable uploads (TUS)** for files over 6 MiB, streamed straight from the gallery - a 50 MB photo never sits in memory.
- **Only on Wi-Fi** (default), **only while charging** (optional), and only when the battery is not low.
- **Folder choices**: the camera roll is always watched; Screenshots, WhatsApp images and Downloads are one switch each.
- **Guards that respect the free plan**: skips files over 50 MB, warns at 70 % of the 1 GB cloud buffer and pauses uploads at 90 %, and keeps your project awake with a tiny query twice a day.
- **Honest status**: a dashboard of queued / uploaded / synced / buffer, the last run in plain language, a paused-project hint, a connection test and an exportable log.
- **QR pairing** from the Windows app - no typing a URL or a key.
- **Battery guidance** for Samsung and other aggressive Android vendors, with links to `dontkillmyapp.com`.
- **Optional backfill** of photos taken before setup.

### On your laptop (Windows)

- **A quiet tray app**: starts with Windows (optional), single instance, no admin rights, and it keeps syncing while the window is closed.
- **Syncs on start, on resume from sleep, on a timer** (1 minute to 1 hour, default 5), and backs off politely when the project is unreachable or paused.
- **Crash-safe by construction**: downloads to a `.part` file, hashes while writing, renames atomically, restores the photo's timestamps, re-hashes the final file - and only then deletes the cloud copy. Kill it at any step and the next run repairs itself; there is no "resume" button to forget to press.
- **Your folder, your layout**: flat or `Year/Month`, with duplicate and collision handling (a second file with the same name never overwrites the first).
- **A photo library**: thumbnails of everything downloaded, click to enlarge with zoom and pan, "show in folder", select-all and a confirmed bulk delete.
- **A live dashboard**: queue counts, cloud buffer, last run, and an activity log - in the same dark interface as the phone.

### The backend (Supabase, free tier)

- **One idempotent SQL file** ([supabase/setup.sql](supabase/setup.sql)) creates the table, indexes, row-level security, the private bucket and its policies, a state-machine trigger, and a schema version - plus [verify.sql](supabase/verify.sql) to check it.
- **Tombstones** keep finished rows tiny, and are pruned after a year.
- **Fits the free plan**: 1 GB of storage, 5 GB of egress, no card - the buffer empties as the laptop syncs.

---

## Get started

1. **Create a free Supabase project** (no credit card).
2. Open the SQL editor, paste **[supabase/setup.sql](supabase/setup.sql)**, and run it. (Then run [verify.sql](supabase/verify.sql) - every row should say `ok`.)
3. Create one account in Authentication → Users - this is the account both apps sign in with.
4. **Install the apps** from [Releases](https://github.com/imajumder/gallerysync/releases): the Windows installer (`GallerySyncSetup-x.y.z.exe`) and the Android APK (sideload it - Android will ask you to allow installs from unknown sources).
5. On Windows, enter your project URL, publishable key, email and password, then **Save and sign in**. On the phone, scan the pairing QR and type the password.

That is the whole setup - about 15 minutes - and after that it just runs.

---

## Good to know

- **v0.1.0 is a single-laptop sync.** The protocol has room for more devices (`device_id` columns, download counts), but the first laptop to purge a photo deletes the cloud copy for everyone. Multi-device is a protocol version bump, not a config change.
- The Android app needs **Android 8.0+** (minSdk 26) and the Windows app **Windows 10+** (x64, .NET 10 self-contained).
- Supabase pauses free projects after a week of inactivity; the phone's keep-alive and the app's dedicated "project paused" message handle it.
- The Windows installer is unsigned for now, so SmartScreen shows "More info → Run anyway". Code signing is on the roadmap.

## Documentation

| | |
| --- | --- |
| [docs/PROTOCOL.md](docs/PROTOCOL.md) | The wire contract both apps implement |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | How the three parts fit, and the Android permission research |
| [docs/DESIGN.md](docs/DESIGN.md) | The shared UI language |
| [docs/RELEASE.md](docs/RELEASE.md) | How a release is built and signed |
| [docs/PLAN.md](docs/PLAN.md) | The phase plan |

## License

[MIT](LICENSE) - use it, fork it, ship it.
