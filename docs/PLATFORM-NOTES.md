# Android platform notes

Facts about Android that shape the design, collected while researching the app. Sources are primary
(AOSP, Linux kernel and USB-IF documents, CUPS, `ipp-usb`, RFCs) unless noted. Things not verified on
real hardware are marked **unverified**; test them on a device before relying on them.

## USB

* Every USB **alternate setting is its own `UsbInterface`**. Claim the interface, then call `setInterface` with
  the alternate you want. Endpoints differ per alternate setting, so read them from the selected one.
* Printer class is `7/1/protocol`: 1 unidirectional, 2 bidirectional, 3 IEEE 1284.4, **4 IPP-over-USB**.
  IPP-over-USB needs **at least two** such interfaces and is *often not alternate 0*. HP also uses a
  non-standard `255/9/1` (seen in `ipp-usb`, in no spec).
* Plan: IPP-over-USB if two or more interfaces offer protocol 4; otherwise legacy protocol 2, then 1.
* `GET_DEVICE_ID`: `bmRequestType 0xA1`, `bRequest 0`, `wValue` configuration index,
  `wIndex = (interface << 8) | alternate`. The reply starts with a big-endian 2-byte length that *includes
  itself*; some printers send little-endian. It works **without claiming** the interface.
* `SOFT_RESET`: `0x23` first, then `0x21` (class request 2). Android has no public `clearHalt` or `resetDevice`;
  the recovery ladder is soft reset, re-select the alternate, reopen the device, ask the user to power-cycle.
* **Permission**: the `requestPermission` `PendingIntent` must be explicit and `FLAG_MUTABLE`, because the
  system returns its result as fill-in extras and an immutable intent ignores them (Android's own sample
  shows `FLAG_IMMUTABLE`, which conflicts with the framework code). Always re-check with `hasPermission`.
  Permission lasts only until the device is unplugged unless the user ticks "use by default".
* **Bulk I/O**: use 16 KiB chunks. A synchronous `bulkTransfer` that times out **loses its partial byte
  count**, so use long timeouts for writes (printers legitimately NAK for a long time) and one-packet reads, or
  the async `UsbRequest` API when exact accounting matters. A zero-byte read means "keep reading", never "end".
* **IPP over USB is HTTP/1.1 on the bulk endpoints** with `Host: localhost` and path `/ipp/print`. One
  exchange per interface at a time. A USB pipe cannot be closed like a socket, so **every response must be
  drained completely** or stale bytes poison the next request. Start reading before writing (a printer may
  answer early, for example to upgrade to HTTPS). Use one pipe for the job and a second for status and cancel.
* **Foreground service**: type `connectedDevice`, which has no timeout. Declaring `CHANGE_WIFI_MULTICAST_STATE`
  (needed for mDNS anyway) satisfies its prerequisite for both USB and network jobs. Start it from visible UI
  or the attach-launched activity; USB attach alone is not an exemption from the background-start rules.
* Android 16 Advanced Protection can block *new* USB data connections while the screen is locked.

### How Platen applies this, and the known weak spot

* Reads are one packet (`maxPacketSize`) at a time with 100 ms timeouts, so a timeout cannot swallow data.
  A failed transfer that returns well before its timeout is treated as an error (unplug, stall); one that
  takes the full timeout is just "nothing arrived".
* **Writes are synchronous with a long timeout (two minutes per 16 KiB chunk) and any failure ends the job**,
  because the platform loses the count of a timed-out write. The weak spot: **cancelling while a chunk is
  blocked** (a printer that has stopped reading, for example out of paper with a full buffer) can wait for
  that timeout, because closing a `UsbDeviceConnection` does not interrupt a synchronous `bulkTransfer` on
  another thread. IPP over USB sends a class `SOFT_RESET` to try to end the transfer; the PJL route closes
  the connection. **Unverified.** If it bites on hardware, the fix is an asynchronous write path
  (`UsbRequest.queue`, `requestWait(timeout)`, `cancel()`) behind the same `UsbHostConnection`.
* A printer that is out of paper normally keeps accepting data until its own buffer is full, which for a
  laser with hundreds of megabytes is more than a typical job, so the job is delivered and the printer
  reports the problem afterwards (USTATUS), which Platen shows as attention.
* The `USB_DEVICE_ATTACHED` intent filter matches USB class 7 on the device or any interface. Whether a
  given printer triggers it (some report class 0 with interfaces only) needs hardware.
* Android lets the user tick "use by default for this device" on the attach prompt, after which the
  permission is granted without the dialog.

## Network

* Discover with `NsdManager` for `_ipp._tcp` and `_ipps._tcp`; ignore `_printer._tcp` entries with port 0.
  Use `registerServiceInfoCallback` on API 34+ and a single-flight resolve queue before that.
  De-duplicate by the TXT `UUID`.
* **Android 17 adds `ACCESS_LOCAL_NETWORK`**, enforced only for apps targeting API 37. Platen targets 36 for
  now and does not declare it. `NsdManager`'s system picker avoids the permission.
* A raw `Socket` is not subject to the cleartext-traffic policy that applies to the platform HTTP stacks. This
  is one reason Platen carries its own small HTTP client.
* Prefer IPPS with trust-on-first-use certificate pinning keyed by printer UUID (printers use self-signed certificates).

## Android's `PrintService` API (verified on a device, API 36)

* A service receives the document as a **PDF through a non-seekable pipe**. The framework does **not** apply
  page ranges: `getPages()` are indices into the file that was written, and `getCopies()` is the service's job.
  `PrintAttributes` cannot express tray, finishing, quality, n-up or paper type; those need an advanced-options
  activity (a key/value bundle of strings and ints).
* **Every framework printing object enforces the main thread** — all `PrintJob` methods, and the discovery
  session's mutators (`addPrinters`, `removePrinters`, even `isDestroyed()`). Calling one from a background
  thread throws `IllegalAccessError` and takes the process down. Read framework state on the main thread, pass
  plain values to the background, post end states back.
* The framework only lets a printer be printed to when its `PrinterInfo` carries **capabilities** and a status
  other than `UNAVAILABLE` (the dialog's `canPrint` check). `PrinterCapabilitiesInfo.Builder.build()` insists on
  a media size, a resolution and a colour mode, each **with a default**, plus non-null margins — a printer that
  says nothing still needs a complete, if conservative, capability report. `STATUS_IDLE` is 1, not 0.
* The job state machine is strict: `start()` only from QUEUED or BLOCKED, `complete()` only from STARTED,
  `fail()`/`cancel()` from any non-terminal state. A manual-duplex wait maps onto `block()` and is lifted with
  another `start()` once the job moves on.
* **The framework wraps every callback in a fresh `PrintJob` object** — the one handed to `onPrintJobQueued`
  is not the same instance as the one handed to `onRequestCancelPrintJob`. Never identify a job by object
  identity; use `PrintJobInfo.getId()` (a `PrintJobId`, value equality). A cancel that arrives while the job
  is still being set up (copied, probed, planned) must be remembered and honoured when the job reaches the
  engine, or it is dropped and the document prints in full.
* `PageRange` is 0-based inclusive (`ALL_PAGES` is `(0, Integer.MAX_VALUE)`); Platen counts from 1. On API 36
  the page ranges getter is `PrintJobInfo.getPages()`; newer sources call it `getPageRanges()`. `getCopies()`
  returns 0 when the app did not set it.
* The system keeps the service bound while jobs run, so it needs no foreground service of its own; Platen still
  runs its own `PrintJobService` to keep the process alive during long jobs, as it does for app jobs.
* The spooler's dialog holds the job in CREATED until the document adapter's layout completes; the print button
  stays disabled until then. Stale framework state from a crashed service can leave a printer marked unavailable
  until the next discovery round re-reports it.
* A print service's lifecycle lives in **system_server** (`PrintManagerService`/`UserState`), not in the spooler:
  it binds every service not listed in the secure setting `disabled_print_services`. That setting is
  **colon-separated** (`pkg/pkg.Class` entries) and watched live, so toggling a service through it is a reliable
  way to force a clean unbind/rebind when a service process was killed and the framework's binding went stale —
  which it does not always recover from on its own, even though `UserState.onServiceDied` schedules a restart.
  Observed on LineageOS after repeated `am force-stop` of a service's app: `dumpsys print` listed the service as
  active and "discovering", `is_bound=false` forever, and none of its printers ever reached the dialog until the
  setting was toggled. See docs/INVESTIGATION-2026-12-16-print-dialog-usb.md.
* A print service's meta-data XML (`res/xml/print_service.xml`, named by the `android.printservice` meta-data)
  accepts three optional attributes the framework parses into `PrintServiceInfo`: `android:settingsActivity`,
  `android:addPrintersActivity`, `android:advancedPrintOptionsActivity` (all public framework attrs). The
  spooler's "Add printer" screen (`AddPrinterActivity`) lists enabled services and shows **"Cannot add
  printers"** as a service's subtitle when it declares no add-printers activity — and its tap handler does
  nothing then. With one declared, the subtitle becomes "Select to add printer" and tapping starts the named
  activity (an `ACTION_MAIN` intent with an explicit component); the spooler only starts activities that are
  **exported**, so that activity must be exported. Platen declares `AddPrintersActivity`, a trampoline that
  opens the app's own add-printer dialog.

## Distribution

* **Play**: new apps and updates must target API 36 from 2026-08-31. Foreground-service use needs a Play
  Console declaration (with a demo video). Declare `android.hardware.usb.host` as `required="false"`.
* **F-Droid**: FLOSS toolchain and dependencies only (Maven Central and Google Maven), no Play Services. A pure
  Kotlin stack means no NDK recipe and no 16 KB page-size work. For reproducible builds disable AGP's
  `dependenciesInfo` blob (done) and watch PNG crunching, VCS info and R8 version.
* Android developer verification (rolling out from 2026-09-30 in some countries, global in 2027) affects
  distribution outside Play too. Watch how it treats sideloaded and F-Droid builds.

## Still unverified (needs a device)

* Whether a zero-length `bulkTransfer` really sends a zero-length packet on OUT.
* Whether `setInterface` fully resets endpoint state on every vendor's controller.
* Whether the USB permission dialog appears when requested from a background service.
* How NSD behaves across vendors (stalled discovery, stale results).
