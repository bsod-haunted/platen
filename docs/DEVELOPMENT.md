# Development guide

## Requirements

| Tool | Version | Notes |
|---|---|---|
| JDK | 17 to 24, **21 recommended** | Gradle 9 + AGP 9. JDK 25 or newer may be too new for the toolchain |
| Android SDK | platform **36**, build-tools 35 or 36 | Platform 37 is *not* needed (see below) |
| Gradle | wrapper (9.6.1) | `./gradlew`, the distribution checksum is pinned |

Point the build at your toolchain. Put your machine's paths in `scripts/env.local.sh` (git-ignored; fish
users: `scripts/env.local.fish`) and source the script:

```bash
# scripts/env.local.sh
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
export ANDROID_HOME=$HOME/Android/Sdk
export GRADLE_USER_HOME=/big/disk/gradle-home      # optional, see below

# then, in each shell
source scripts/env.sh          # fish: source scripts/env.fish
```

and create `local.properties` (also git-ignored) pointing at your SDK:

```properties
sdk.dir=/path/to/Android/Sdk
```

`GRADLE_USER_HOME` is optional. Android builds download a few GB of dependencies there, so if your home
disk is small, point it at a bigger one. Deleting the directory reclaims the space.

## Everyday commands

```bash
./gradlew build                       # compile, unit tests, lint, assemble debug and release
./gradlew test                        # unit tests only (fast, pure JVM)
./gradlew :protocol:ipp:test          # one module
./gradlew :app:installDebug           # install on a connected device or emulator
```

CI runs `./gradlew build -Pplaten.warningsAsErrors=true`. Run the same before you push.

## Trying the app without a printer

`FakeIppPrinter` is a real HTTP/IPP server. Run it on your computer:

```bash
./gradlew :testing:fake-printer:run --args="inkjet 6310"     # raster-only inkjet, shaped like a DeskJet 3700
./gradlew :testing:fake-printer:run --args="laser 6311"      # PDF-capable laser with duplex and trays
```

From the Android emulator the host machine is `10.0.2.2`, so in the app choose *Add printer* and type
`10.0.2.2:6310` (Platen finds the IPP path itself). Received jobs are written next to the fake printer
(`testing/fake-printer/fake-printer-job-N.pwg`, git-ignored) so you can inspect exactly what a printer would
receive. A PWG Raster file can be checked with any independent decoder.

### Against a virtual AirPrint printer

CUPS's `ippeveprinter` (Debian/Ubuntu package `cups-ipp-utils`) behaves like an AirPrint printer: it
announces itself over Bonjour with the `_universal` subtype and a `URF` TXT key, and with `-k` keeps every job
it receives. On a Linux machine with Avahi running:

```bash
ippeveprinter -v -k -2 -p 8631 -d ~/ipp-jobs -r _universal -M Platen -m "Test Printer" \
  -f image/urf,image/pwg-raster "Platen Test"
```

It then shows up in *Add printer* under the printers on your network, marked *AirPrint*. Leave
`application/pdf` out of `-f` to make Platen (and an iPhone) send raster. Without the phone, the opt-in
`LivePrinterTest` probes it and prints a two-sided job in each raster format it lists:

```bash
PLATEN_LIVE_IPP=ipp://<that-machine>:8631/ipp/print ./gradlew :route:ipp:test --tests '*LivePrinterTest*' -i
```

### Trying each format on a printer

When a printer accepts more than one format Platen can write, the print screen shows *Send as* under the
printer: PWG Raster, Apple Raster, PCL XL, PDF, or a PDF made of page images. The choice is stored with the
printer and also applies to jobs from Android's print dialog; *Automatic* restores the planner's own choice.
*Technical details* at the bottom of the screen shows the format, resolution and colour type a job will use.

### USB without a printer

An emulator has no USB host, so the USB stack is tested in plain JVM tests: `testing:usb` simulates a USB
host (claim, alternate settings, packet-sized reads, timeouts, unplugging) in front of the fake IPP and PJL
printers, and `route:usb` / `transport:usb` tests print through it. Run them with `./gradlew :route:usb:test
:transport:usb:test :route:pjl:test`. Only the thin Android adapter (`platform:usb`) needs a real device with an
OTG cable; see [the E42540 notes](printers/hp-laserjet-managed-mfp-e42540.md) for the first-test checklist.

### Debug builds: USB wire log and job capture

Two diagnostics exist in **debug builds only**; release builds contain neither (the release variants of
`UsbDebug` and `JobCapture` do nothing).

* **USB wire log.** Every open, claim, release, `SET_INTERFACE`, control and bulk transfer is logged to
  logcat (tag `PlatenWire`) and to `Android/data/io.github.zsozso01.platen/files/capture/usb-wire.log`.
  It holds transfer sizes, results and timings and the first 16 bytes of each job (the page-language
  header), not the document. The file is capped at 1 MiB and rotated once to `usb-wire.log.1`.
* **Job capture** is **off by default**. When it is on, each job document is copied to the same
  `capture/` folder before it is sent, as `job-<time>.<format>`, so the exact bytes can be compared
  with what another host sends. Only the last 3 captures are kept; while it is off, earlier captures are
  deleted at the next job. These copies are the documents you printed: switch it off when you are done.

```bash
adb shell run-as io.github.zsozso01.platen touch files/capture-jobs   # switch job capture on
adb pull /sdcard/Android/data/io.github.zsozso01.platen/files/capture/
adb shell run-as io.github.zsozso01.platen rm files/capture-jobs      # switch it off again
```

### Checking PCL XL output without a printer

GhostPCL (`gpcl6`, from Artifex's ghostpdl releases or a distribution's `ghostpcl` package) is an independent PCL XL
interpreter. It is AGPL software, so it is never added to the repository or the app; it only runs as an external
program. With it installed, an opt-in test renders what Platen writes and compares every pixel:

```bash
PLATEN_GPCL6=/usr/bin/gpcl6 ./gradlew :protocol:raster:test --tests '*PclXlOracleTest*' --rerun-tasks
```

Without `PLATEN_GPCL6` the test does nothing. On Windows point it at `gpcl6win64.exe`.

## Layout

See [ARCHITECTURE.md](ARCHITECTURE.md) for the module map and the dependency rules. In short:
`protocol/*` is pure Kotlin and easiest to work on; `platform/*` and `app` need the Android SDK.

## Conventions

* Kotlin, official code style (`.editorconfig` is the source of truth), 120 columns.
* Library modules use **explicit API mode**: every public declaration has an explicit visibility and type.
* Tests: JUnit 5 with `kotlin.test`. Parsers get byte-exact tests *and* malformed-input tests.
* Test data that looks like a real device dump must be marked **synthetic** unless it really is one,
  and real dumps must have serial numbers, host names, MAC and IP addresses removed.
* No new network destinations except a printer the user chose. No analytics, ads or accounts. Ever.

## Pinned versions, and why

Versions live in `gradle/libs.versions.toml`. Some are deliberately *not* the latest:

* **AndroidX** (`core-ktx` 1.18, `lifecycle` 2.10, Compose BOM 2026.06.01): newer releases require
  `compileSdk` 37. We compile against 36 so contributors do not need a preview-era SDK platform. Bump them
  together with `compileSdk` when platform 37 is a normal download.
* **Gradle 9.6.1** is the oldest version AGP 9.4 accepts, and therefore the one it is tested with.
* **Kotlin 2.3.x** matches the Kotlin that Gradle 9.x embeds for build scripts, which keeps the
  convention plugins in `build-logic` simple.

## Troubleshooting

* **"Minimum supported Gradle version is ..."**: the wrapper is pinned; use `./gradlew`, not a system `gradle`.
* **"requires libraries and applications that depend on it to compile against version 37"**: a dependency
  was bumped past what `compileSdk` 36 allows. Revert it or move everything to 37.
* **Build fails in a path with spaces**: Gradle and AGP are fine with them, but native (NDK/CMake) builds
  and some shell scripts are not. Platen has no native code today; if that changes, keep the checkout
  path free of spaces.
* **Gradle runs out of disk**: the cache lives in `GRADLE_USER_HOME` (default `~/.gradle`); delete it to reclaim space, or move it with `GRADLE_USER_HOME`.
