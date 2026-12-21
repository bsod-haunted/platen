<div align="center">

# Platen

**Print from Android the way you print from a PC.**<br>
Open source · No ads · No account · No telemetry

[![CI](https://github.com/zsozso01/platen/actions/workflows/ci.yml/badge.svg)](https://github.com/zsozso01/platen/actions/workflows/ci.yml)
[![License: Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84.svg)
![Status: pre-alpha](https://img.shields.io/badge/status-pre--alpha-orange.svg)

</div>

> **Pre-alpha, built in public.** Printing over Wi-Fi and over a USB cable works end to end against
> *simulated* printers (real HTTP/IPP and PJL servers and a USB stack simulator, used for development), but
> **nothing has been tried on a real printer yet**. Follow along in the [roadmap](docs/ROADMAP.md), and see
> [what works today](#what-works-today).

<p align="center">
  <img src="docs/images/home.png" width="260" alt="Home screen with one printer, ready">
  &nbsp;&nbsp;
  <img src="docs/images/print.png" width="260" alt="Print screen: live preview, sheet count and settings">
</p>
<p align="center"><sub>Screenshots from an Android 15 emulator printing to the built-in fake printer (no real printer involved).</sub></p>

Android's built-in print dialog gives you a handful of options, and manufacturer apps want accounts,
show ads and only support their own printers. Platen is a different take: a printing app that talks
**directly to your printer using open standards**, and exposes the controls you would expect on a computer.

## The idea

* **Direct, standards-based printing.** IPP/IPPS, USB, raw JetDirect, PDF, PostScript, PCL, PJL. No vendor app, no cloud.
* **PC-class settings.** Page ranges, copies and collation, paper size and tray, duplex and binding, colour, quality and resolution, scaling (actual size, fit, fill, custom), margins, pages per sheet, booklets, reverse order, odd/even, saved presets, print preview.
* **Detects what your printer can do, instead of guessing.** Platen asks the printer for its capabilities and
  adapts the settings screen. There is no giant printer database to maintain. Whatever the printer cannot
  do in hardware (for example duplex on a simplex inkjet), Platen does itself and tells you.
* **Works with a USB cable.** Plug a printer into your phone with an OTG adapter.
* **Respects you.** No ads, no account, no telemetry, no off-device traffic except to your printer. See [PRIVACY](docs/PRIVACY.md).

## How it works

```mermaid
flowchart LR
    D["Document<br/>PDF · image · text"] --> R["Renderer<br/>select pages · impose · rasterise"]
    R --> B["Backend<br/>page language"]
    B --> J["Job protocol<br/>IPP · PJL · raw"]
    J --> T["Transport<br/>TCP · TLS · USB"]
    T --> P[("Printer")]
```

Each stage is a plug-in point, so supporting a new printer language or connection means writing one
module, not touching the rest. Details in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## What works today

| | |
|---|---|
| ✅ IPP: binary codec, HTTP framing, client (`Get-Printer-Attributes`, `Print-Job`, `Validate-Job`, job status, cancel), typed capability view | tested, fuzzed |
| ✅ PJL: job headers, queries, status and `INFO VARIABLES` parsing | tested |
| ✅ PJL route (classic PDF/PostScript/PCL printers): probe, settings the printer lists, job and device status, attention (paper out), cancel; degrades honestly when a printer is silent or write-only | tested against a fake PJL printer |
| ✅ USB stack: interface planning (IPP over USB, classic), IPP-over-USB connector with pooling and recovery, host rules (claim then alternate setting, one-packet reads, soft reset, Device ID), IPP-first with PJL fallback, Apple Raster jobs on the classic interface (document + UEL end marker) | tested against a USB simulator that is as unforgiving as the Android API |
| ✅ PDF backend: a PDF made of page images, so page ranges, reverse, n-up, booklets, margins, manual duplex and photos work on printers that take PDF but no raster format | output checked with poppler and ghostscript |
| ✅ IEEE 1284 Device ID parsing (USB printers) | tested |
| ✅ PWG Raster writer and reader (the format driverless inkjets accept) | matches the spec's own samples byte for byte |
| ✅ Apple Raster (URF) writer and reader (the format AirPrint printers accept) | byte-identical to CUPS's own writer, checked by `scripts/urf-oracle-check.sh` |
| ✅ PCL XL (PCL 6) raster writer, for lasers that take PCL but no PDF | rendered pixel for pixel by GhostPCL; **not yet tested on a printer** |
| ✅ Layout planner: page ranges, reverse, odd/even, scaling, margins, orientation, pages per sheet, booklet | tested |
| ✅ Print planner: from what a printer reports, decides per setting whether the printer or Platen does it (PDF pass-through vs raster, duplex, collation, ...) | tested |
| ✅ Print engine and IPP route: plan, render, send, follow, cancel, report paper-out, manual duplex | tested end to end against a fake printer on a real socket |
| ✅ Fake IPP printer for development without hardware | tested |
| ✅ The Android app: add a printer by address or from a USB cable, pick a PDF or image (or share/"open with" into Platen), live preview, settings built from what the printer reports, print, progress, cancel, manual duplex, a shareable diagnostics report | Wi-Fi flow works on an Android 15 emulator against the fake printer; **the USB flow cannot run on an emulator and is not yet on real hardware** |
| ✅ Rendering with Android's own `PdfRenderer` in bounded-memory bands, including sideways pages and several pages per sheet | 25 instrumented tests on an emulator |
| ✅ Finding printers automatically with mDNS (`NsdManager`), shown in the Add dialog. A printer whose Bonjour record lists Apple Raster (a `URF` key) is marked *AirPrint*; AirPrint is IPP, so it prints through the same IPP route as any other network printer, and the page format still follows what the printer reports | interpretation of DNS-SD records is unit-tested; verified on a POCO F1 (LineageOS) against a virtual AirPrint printer (`ippeveprinter`) and printers shared by CUPS, and a job printed |
| 🚧 The first test on a real printer | needs hardware |
| ✅ Saved settings presets (global, stored as plain JSON, applied by name) | unit-tested; verified on an emulator |
| 📋 Android print service, translations | see [roadmap](docs/ROADMAP.md) |

## First validation printers

The architecture is not built around any manufacturer. Two printers were chosen because together they
cover most of the design:

* **HP DeskJet 3700 series**, over Wi-Fi: a low-end inkjet that accepts *no PDF* and only driverless
  raster formats. Proves the raster pipeline. [Notes](docs/printers/hp-deskjet-3700.md)
* **HP LaserJet Managed MFP E42540**, over USB: a laser that takes PDF, PostScript and PCL natively.
  Proves the USB path (IPP over USB first, PJL as the fallback). [Notes](docs/printers/hp-laserjet-managed-mfp-e42540.md)

Nothing has been tested on real hardware yet. Both notes list what is verified, what is inferred and
what is still unknown. **If you have a printer, a [compatibility report](https://github.com/zsozso01/platen/issues/new?template=printer_report.yml)
helps more than anything else.**

## Build it

Requires JDK 21 and the Android SDK (platform 36). Full guide: [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md).

```bash
git clone https://github.com/zsozso01/platen.git
cd platen
echo "sdk.dir=$ANDROID_HOME" > local.properties
./gradlew build
```

Try it without a printer: `./gradlew :testing:fake-printer:run --args="inkjet 6310"`, then add
`ipp://10.0.2.2:6310/ipp/print` from the Android emulator.

## Contributing

Very welcome, especially printer reports and protocol work. Start with [CONTRIBUTING.md](CONTRIBUTING.md).
The `protocol/*` modules are pure Kotlin and the easiest place to begin.

## Documentation

* [Architecture](docs/ARCHITECTURE.md) · [Roadmap](docs/ROADMAP.md) · [Development](docs/DEVELOPMENT.md) · [Android platform notes](docs/PLATFORM-NOTES.md)
* [Printer notes](docs/printers/) · [Decision records](docs/adr/) · [Privacy](docs/PRIVACY.md) · [Security](SECURITY.md)

## License

[Apache License 2.0](LICENSE).

HP, DeskJet, LaserJet and other product names are trademarks of their respective owners. They are used
here only to say which printers were tested. Platen is an independent project and is not affiliated with or
endorsed by any printer manufacturer.
