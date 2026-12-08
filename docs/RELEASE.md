# Releasing

Two workflows, one rule: a tag is a release.

- `.github/workflows/ci.yml` runs the protocol vectors and the simulated loop, the
  Android unit tests and the Windows tests on every push and pull request.
- `.github/workflows/release.yml` runs on a `v*` tag: it builds the signed APK
  and the Windows installer, verifies the APK signature, writes SHA-256
  checksums, and publishes a GitHub Release with all three files.

## One-time setup: the signing key

The release key must never be in the repository. It was generated locally as
`android/release.jks` with its passwords in `android/keystore.properties`; both
are git-ignored. **Back both up somewhere safe**: without them, updates can no
longer be installed over an existing app on a user's phone.

Add four repository secrets (GitHub → Settings → Secrets and variables → Actions):

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | `[Convert]::ToBase64String([IO.File]::ReadAllBytes("android\release.jks"))` |
| `ANDROID_KEYSTORE_PASSWORD` | `storePassword` from `android/keystore.properties` |
| `ANDROID_KEY_ALIAS` | `galleriesync` |
| `ANDROID_KEY_PASSWORD` | `keyPassword` from `android/keystore.properties` |

The release job refuses to publish if any of them is missing - a debug-signed APK
is never attached to a release.

## Cutting a release

1. Update the version where it is written by hand: `android/app/build.gradle.kts`
   (the default `versionName`) and `windows/installer/GallerySync.iss`
   (`AppVersion`, when building locally). The workflow overrides both from the tag.
2. Make sure `master` is green and pushed.
3. Tag and push:

   ```
   git tag v0.1.0
   git push origin v0.1.0
   ```

4. Watch the Release workflow. The GitHub Release gets `GallerySync-v0.1.0.apk`,
   `GallerySyncSetup-0.1.0.exe` and `SHA256SUMS`.

## Building the same artifacts locally

```
# signed APK (needs android/keystore.properties)
cd android && ./gradlew assembleRelease "-PversionName=0.1.0" "-PversionCode=1"
# app/build/outputs/apk/release/app-release.apk

# Windows installer
dotnet publish windows/src/GallerySync.Tray/GallerySync.Tray.csproj -c Release -r win-x64 --self-contained -o windows/publish
ISCC.exe /DAppVersion=0.1.0 windows/installer/GallerySync.iss
# windows/installer/Output/GallerySyncSetup-0.1.0.exe
```

## What is not in a release

Nothing from the machine that builds it: no `.env`, no keystore, no settings
file, no downloaded photos. The repository history was checked for the project
URL, key and email before it was first pushed.
