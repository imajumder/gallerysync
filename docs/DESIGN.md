# GallerySync design language

One spec, two implementations: Jetpack Compose on the phone (dark first) and WPF on
Windows (dark first). Token names and component names are the same on both sides,
so a screen can be described once and checked twice. The OS font is the only
deliberate difference.

## Principles

1. **One primary action per screen.** Everything else is a text action or a row.
2. **Show the state, not the machinery.** A status pill and a sentence beat a list
   of counters; details are one tap away.
3. **Quiet surfaces.** No borders around everything, no shadows; separation comes
   from tone and spacing.
4. **Motion explains, never decorates.** A transition says where you came from;
   a spinner says work is happening. Nothing loops for its own sake.
5. **Same words everywhere.** One word per concept on both platforms.

## Tokens

### Colour (dark, primary) - palette A: warm graphite + amber

| Token | Value | Use |
| --- | --- | --- |
| `canvas` | `#141311` | Window / screen background |
| `surface` | `#1B1A17` | Cards, sheets |
| `surfaceElevated` | `#24221E` | Inputs, nested rows, hover |
| `ink` | `#F3F0EA` | Primary text |
| `muted` | `#A39E93` | Secondary text, captions |
| `line` | `#2E2B26` | Hairlines only where tone is not enough |
| `accent` | `#F5B84C` | Primary actions, links, selection |
| `accentInk` | `#2A1D05` | Text on the accent |
| `accentSurface` | `#3A2C10` | Accent-tinted cards |
| `success` | `#4ADE80` | Synced, access granted |
| `warning` | `#FB923C` | Buffer 70 %, selected-only access |
| `danger` | `#F87171` | Failed, paused, blocked |

Queue states: `local` = muted, `pending` = warning, `uploaded` = accent,
`synced` = success, `skipped` = muted, `failed` = danger.

The light set exists in the same token names and lands in Phase 2.

### Type

| Role | Size / weight | Use |
| --- | --- | --- |
| Display | 28 / 600 | Screen titles |
| Title | 22 / 600 | Section hero |
| Section | 18 / 600 | Card titles |
| Body | 15 / 400 | Sentences, rows |
| Label | 13 / 500 | Buttons, pills |
| Caption | 12 / 400 | Hints, logs |

### Spacing and shape

4 / 8 / 12 / 16 / 24 / 32. Page padding 24, card padding 16, row height 56.
Cards 20, inputs 14, primary button pill, pills fully rounded.

### Motion

| Name | Duration | Easing |
| --- | --- | --- |
| Fast | 120 ms | `cubic-bezier(0.2, 0, 0, 1)` |
| Standard | 200 ms | `cubic-bezier(0.2, 0, 0, 1)` |
| Emphasised | 320 ms | `cubic-bezier(0.2, 0, 0, 1)` |

Screen changes: fade + 8 dp slide in the direction of travel. Both platforms
honour the system "remove animations" setting in Phase 2.

## Components

| Component | Android | Windows | Notes |
| --- | --- | --- | --- |
| `AppHeader` | `AppHeader` | header in page | Title, optional subtitle and back |
| `PrimaryButton` | `PrimaryButton` | `PrimaryButton` | Pill, accent, one per screen |
| `SecondaryButton` | `SecondaryButton` | `SecondaryButton` | Tonal, no border |
| `TextAction` | `TextAction` | `TextAction` | Inline link-like button |
| `InfoCard` | `InfoCard` | `InfoCard` | Surface, 20 radius, 16 padding |
| `WarningCard` | `WarningCard` | `WarningCard` | Danger-tinted |
| `StatusPill` | `StatusPill` | `StatusPill` | neutral / accent / success / warning / danger |
| `ListRow` | `ListRow` | `ListRow` | Label left, value right |
| `SwitchRow` | `SwitchRow` | `SwitchRow` | Label, optional description, switch |
| `StepDots` | `StepDots` | `StepDots` | Setup progress |
| `ProgressRing` | `ProgressRing` | `ProgressRing` | Buffer usage |
| `EmptyState` | `EmptyState` | `EmptyState` | Title + one sentence |
| `LogViewer` | `LogViewer` | `LogViewer` | Mono, muted, collapsed by default |
| `Snackbar` | Snackbar | Toast strip | One line, auto-dismiss |

## Copy glossary

| Concept | The only wording |
| --- | --- |
| Connected project | "Connected" / "Not connected" |
| Photo access | "Full library", "Selected photos", "No access" |
| Battery | "Battery optimisation" |
| Buffer | "Cloud buffer" |
| Queue | "Ready to upload", "Uploaded, waiting for the laptop", "Synced", "Skipped", "Failed" |
| Run | "Last run" |
| Actions | "Sync now", "Save", "Scan the QR", "Export log" |

## Screen parity checklist

| State | Android | Windows |
| --- | --- | --- |
| Nothing configured | Onboarding | Project page, empty state |
| Signed in, no access | Permissions | - (desktop has no runtime access) |
| Battery optimisation on | Battery | - |
| Idle | Status | Status |
| Syncing | Status, busy button | Status, busy ring |
| Paused project | Status warning | Status warning |
| Buffer 70 / 90 % | Status ring, warning / danger | Status ring, warning / danger |
| Error | Status pill + sentence | Status pill + sentence |
| All synced | Status success | Status success |
| Pairing | Scanner | QR panel |
