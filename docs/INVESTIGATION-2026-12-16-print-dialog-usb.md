# Investigation notes, 2026-12-16: system print dialog + USB M2070 on the phone

Working notes for an open investigation (uncommitted). Everything below was verified live on
phone `<adb-serial>` (LineageOS Android 15, POCO F1) over **wireless adb: `adb -s <phone-ip>:5555`**
(USB cable is NOT connected to the PC any more; the phone's USB-C port carries the Samsung printer via OTG).

## The two bugs reported by the user

1. **"Printer added via the Platen app did not show up in the test print app printer menu."**
2. **"In the Platen app the system reports no supported capabilities"** — screenshot showed Platen's own
   print screen saying: *"This cannot be printed: The printer accepts none of the formats Platen can
   produce (printer reports: nothing)"* for the USB-attached Samsung M2070.

## Current status: both root-caused

### Bug 1 — framework-side binding went stale after force-stopping Platen (environmental, workaround found)

The framework side of a print service lives in **system_server**, not in the spooler process:

* `PrintManagerService` (system_server) watches the secure setting `disabled_print_services` live
  (`registerContentObservers` → `onChange` → `UserState.updateIfNeededLocked`).
* `UserState.onConfigurationChangedLocked` creates a `RemotePrintService` for every installed service
  that is **not** in `mDisabledServices`; "installed" = declares `android.permission.BIND_PRINT_SERVICE`
  (`UserState.readInstalledPrintServicesLocked`, which also *skips and logs* services lacking that permission).
* `RemotePrintService.ensureBound()` does the actual `bindServiceAsUser` (flags
  `BIND_AUTO_CREATE | BIND_FOREGROUND_SERVICE | BIND_INCLUDE_CAPABILITIES | BIND_ALLOW_INSTANT`).
* The spooler UI (`PrintActivity` → `PrinterRegistry` → `FusedPrintersProvider`) queries
  `PrintManager.getPrintServices(PrintManager.ENABLED_SERVICES)` and drives
  `createPrinterDiscoverySession()` / `startPrinterDiscovery()`; the framework routes those per service.
* The spooler's `canPrint` (PrintActivity ~line 1764 of android-cs/17) requires
  `capabilities != null && status != STATUS_UNAVAILABLE`.

**What went wrong:** after repeated `adb install -r` + `am force-stop io.github.zsozso01.platen` during
development, the framework was left with `ConnectionRecord … DEAD` entries and
`is_bound=false` forever: dumpsys listed Platen as an active, "discovering" service, but the service
process was never bound, so `onCreatePrinterDiscoverySession` never ran and no Platen printer ever
reached the dialog. `UserState.onServiceDied` is *supposed* to recover (it removes the service and
schedules a config re-read after 500 ms — `SERVICE_RESTART_DELAY_MILLIS`), but empirically it did
**not** recover here; `dumpsys print` kept showing the dead active-service entry indefinitely.

**Workaround that restored everything (verified):** toggle the service off/on in the framework's eyes:

```
adb shell settings put secure disabled_print_services "<bips>:io.github.zsozso01.platen/io.github.zsozso01.platen.printservice.PlatenPrintService"
# wait, then remove Platen from the list again:
adb shell settings put secure disabled_print_services "<bips>"
```

**CRITICAL FORMAT DETAIL:** `disabled_print_services` is **colon-separated**
(`UserState.COMPONENT_NAME_SEPARATOR = ':'`, entries are `ComponentName.flattenToShortString()` =
`pkg/pkg.Class`). A comma-separated value parses to nothing — my first attempts were silent no-ops
because of this.

After the toggle: `PlatenDiscovery` logs showed `onCreatePrinterDiscoverySession` →
`onStartPrinterDiscovery, 3 saved printers` → probes → `addPrinters done`, and the system dialog's
dropdown listed Platen's printers again (Samsung M2070 network, Zebra ZPL/SATO, USB M2070).

**Open question (needs one clean test):** is the dead-binding state *only* reachable via my
force-stops (i.e. an artifact of the dev loop), or does LineageOS's aggressive background-process
killing produce the same stuck state for a normal user? Clean test: reboot the phone, never force-stop
Platen, add a printer, open the system dialog — then force-stop Platen once and see whether the
printers disappear from the dialog again and stay gone. If force-stop reproducibly bricks the binding,
that is a platform behaviour to document in PLATFORM-NOTES (nothing in Platen's code can fix
system_server's state; only toggling the setting / rebooting can).

**RESOLVED by the reboot test (2026-12-16):** after a clean reboot the framework binds Platen on its
own (`is_bound=true`), discovery runs, and all three printers reach the dialog. Four consecutive
`am force-stop`s each triggered the framework's 500 ms restart (`SERVICE_RESTART_DELAY_MILLIS`) and the
binding stayed alive every time (`is_bound=true`, fresh pid). The DEAD-stuck state is therefore **not**
reproducible from force-stops alone — it was an artifact of my dev loop (repeated `install -r` +
force-stop of both Platen *and* the spooler in quick succession, which also races the spooler's own
discovery). Conclusion: no user-facing bug in Platen here; the toggling workaround remains the recovery
if a device ever does get stuck, and PLATFORM-NOTES records the mechanism. Bug 1 is closed as
"environmental, not reproducible on a clean system".

### Bug 2 — the USB M2070 legitimately reports no printable formats (not a bug in the strict sense)

The discovery probe log (added as temporary `Log.i("PlatenDiscovery", …)` — see cleanup list) showed
the three saved printers' probed formats:

* `Samsung M2070 Series` (network `ipp://<print-server-ip>`, i.e. the **CUPS queue**): ~26 formats —
  CUPS accepts everything and converts (that's why network printing works).
* `Zebra ZPL Label Printer (SATO WS408…)`: formats, fine.
* `M2070 Series` (**USB**, `usb:04e8:3469:…`, the one just plugged in): `caps:[]` — **empty formats**.

(Confirmed after granting USB permission and ticking "always": the USB entry is still `caps:[]`. The
two M2070 rows are distinct saved printers — the network one has the CUPS-like list, the USB one is
empty. The earlier confusion was reading the network row's formats as the USB row's.)

So the USB probe *succeeded* but found nothing Platen can produce. Path: `UsbJobProtocol` (AUTO) →
no IPP-over-USB interfaces on this printer → falls back to the classic interface + PJL
(`PjlJobProtocol.probe`) → `PjlCapabilityMapper.map` builds `formats` from the IEEE 1284 `CMD:`
field (via `PrinterLanguage.fromToken`) plus PJL `LANGUAGES`. The M2070 is a **host-based (Samsung
SPL) laser**: its `CMD:` field either lists only tokens `fromToken` does not model (SPL) or is
absent, and the printer does not answer the PJL `INFO` queries in a way that yields LANGUAGES →
`formats` empty → `PrintPlanner.plan` throws *"The printer accepts none of the formats Platen can
produce (printer reports: nothing)"*. Platen has **no SPL backend** (roadmap: page languages beyond
M6), so over USB this printer is genuinely undrivable by Platen today. **The network/CUPS path is the
supported way to use the M2070.**

Possible improvements (not done): detect "device ID claims only unmodelled tokens" and say something
concrete ("this printer speaks only a proprietary language over USB; use its network queue"); note
that over the system print dialog the USB printer still appears with fallback caps (A4/300dpi/mono,
from `FrameworkCapabilities`) and would fail at plan time with the same message.

## Follow-up fixed the same day: "Platen cannot add printers" in the system's Add-printer screen

The user could not add printers *from* the system dialog: the spooler's "Add printer" screen listed
Platen with the subtitle "Cannot add printers" and taps did nothing. Root cause: the framework reads
the print-service meta-data XML (`res/xml/print_service.xml`) and exposes its `android:addPrintersActivity`
attribute as `PrintServiceInfo.getAddPrintersActivityName()`; the spooler's `AddPrinterActivity` shows
"Cannot add printers" and ignores taps when that attribute is empty. Platen's meta-data XML existed but
was empty.

Fix (verified end-to-end on the phone, 2026-12-16):

* `res/xml/print_service.xml` now declares `android:addPrintersActivity="io.github.zsozso01.platen.printservice.AddPrintersActivity"`.
* New exported `printservice/AddPrintersActivity`: a trampoline that starts `MainActivity` with
  `EXTRA_OPEN_ADD_PRINTER`; `MainActivity.handleIncoming` turns that into the add dialog (`needsPrinterFirst`).
  Exported because the spooler only starts exported activities (it queries and checks `activityInfo.exported`).
* Verified on the phone: the screen now shows "Select to add printer" under Platen; tapping it opens
  Platen's add dialog; adding a printer through it saved the printer ("Ready", no duplicate — printer ids
  are address-derived, so re-adding an address updates in place) and it kept showing in the system print dialog.

Mechanism documented in docs/PLATFORM-NOTES.md and ADR 0012.

## Environment state (important for continuing)

* Phone adb is **wireless**: `adb -s <phone-ip>:5555`. `adb devices` also shows the stale
  USB serial `<adb-serial>` while the cable is connected; after unplug only the wireless one remains.
* The Samsung M2070 is attached to the **phone** (OTG), not to the PC.
* `disabled_print_services` (secure, user 0) is currently
  `com.android.bips/com.android.bips.BuiltInPrintService` — the user asked to disable the built-in
  service; done via settings (device-level, not code).
* Emulator `platen-test2` (`emulator-5556`, rooted) still runs with the same build; old AVD deleted.
* Throwaway test client `/tmp/opencode/printtest` (`io.github.platentest`) installed on phone and
  emulator; buttons: PRINT TEST PAGE / CANCEL LAST JOB / SHARE PDF WITH PLATEN (its "Open print
  settings" button uses an intent that does not resolve on the phone — correct action is
  `android.settings.ACTION_PRINT_SETTINGS`; cosmetic, test app only).

## Temporary debug code — REMOVED (2026-12-16, after the reboot test)

* `PlatenPrintService.kt`: the `Log.i("PlatenDiscovery", …)` in `onCreatePrinterDiscoverySession` — removed.
* `PlatenPrinterDiscoverySession.kt`: the four `Log.i("PlatenDiscovery", …)` lines in
  `onStartPrinterDiscovery` — removed.

## Next steps

1. Clean-room test of bug 1 (reboot phone, no force-stop; then force-stop once; observe dialog).
   Decide: platform quirk to document, or reproducible LineageOS issue.
2. Decide how to present the USB M2070 limitation (better planner message? docs/printers note?).
3. Remove temporary debug logs, run `./gradlew test build -Pplaten.warningsAsErrors=true`, reinstall.
4. Everything stays uncommitted until the user says so.