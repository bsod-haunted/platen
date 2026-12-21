# Roadmap

Platen is built in public and is **pre-alpha**. This is the plan, in the order it will be built. Dates are
deliberately absent: the order matters more than the calendar. Priorities, as set out in the
[README](../README.md): reliability first, then broad standards-based compatibility, then PC-class
settings, then UX.

## Milestones

| | Milestone | State |
|---|---|---|
| M0 | **Foundation**: repo, Gradle build, CI, docs, community files | ✅ done |
| M1 | **Foundations**: protocol libraries (IEEE 1284 Device ID, PJL, IPP codec/HTTP/client/typed attributes, PWG Raster), domain model, layout planner, fake printer for tests | ✅ done |
| M2 | **Wi-Fi MVP** (target: HP DeskJet 3700). Done and tested without hardware: capability probe, planner, PWG Raster, IPP `Print-Job`, job status, cancel, manual duplex. The Android app (add by address, PDF/image rendering, preview, settings, print, progress, cancel, manual duplex) is built and works against the fake printer on an emulator. mDNS discovery is built and **works on a real network** (verified: removing and re-adding a printer found it by auto-detection). **Still to do:** the first test on a real DeskJet | 🚧 in progress |
| M3 | **USB MVP** (target: HP LaserJet E42540). Done and tested without hardware: interface planning, IPP-over-USB connector, PJL route, PDF-from-images backend, host rules, Android adapter, permission flow, add/list/print in the app, diagnostics report. **Done:** the first real-hardware test ran on a Samsung M2070 over USB from a POCO F1 (2026-12-20): URF prints correctly once the `SET_INTERFACE` fix is in; see its [notes](printers/samsung-m2070-series.md). **Still to do:** the first test on a real E42540 (see its [notes](printers/hp-laserjet-managed-mfp-e42540.md)); an asynchronous bulk-write path if synchronous writes prove unable to cancel | 🚧 in progress |
| M4 | **PC-class settings**: page ranges, reverse, odd/even, pages per sheet, booklet, scaling (actual / fit / fill / custom), margins, saved presets, print preview | ✅ done |
| M5 | **System integration**: share/"open with" target, Android `PrintService` provider. Both are built: the VIEW/SEND intent filters make Platen a print/open target, and the PrintService puts Platen's printers in the system print dialog with their real capabilities; jobs from other apps run through Platen's pipeline, with progress and cancel bridged. Verified end-to-end on the emulator (job reached the CUPS queue, cancel propagated). **Done:** the first phone-hardware test ran on a POCO F1 (LineageOS) with a real printer attached (2026-12-20) — the job went through Platen's pipeline to a real M2070 and printed correctly after the USB fix. | 🚧 in progress |
| M6 | **Release**: accessibility pass, translations, F-Droid metadata, Play listing, signed reproducible builds | 📋 |

## After M6 (not promised, in rough order)

* More page languages: PCLm, PostScript, PCL 5, vector PCL XL (Apple Raster (URF) landed early — see [ADR 0013](adr/0013-apple-raster-urf.md); raster PCL XL too — see [ADR 0014](adr/0014-pcl-xl-raster.md))
* More job protocols and transports: raw TCP 9100 + PJL, LPD, IPPS with trust-on-first-use certificates
* Wi-Fi Direct onboarding
* A small data-driven quirks table for printers that are known to misbehave (the first real one: the M2070 drops a job's first packet after `SET_INTERFACE` — see [its notes](printers/samsung-m2070-series.md))
* Per-printer vendor extensions only where a vendor *documents* them

## What would change the order

* A real printer behaving differently from what the documentation says. Hardware results always win.
* Contributors. M1 was designed so the protocol libraries are self-contained and easy to extend.

## Explicitly out of scope for now

* Printers that need a proprietary, undocumented driver and expose no standard language
* Cloud printing, accounts, analytics, ads
* Scanning (a different problem; sibling projects such as sane-airscan exist)
