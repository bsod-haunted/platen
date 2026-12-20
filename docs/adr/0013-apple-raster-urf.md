# 0013. Apple Raster (URF) is written by our own encoder, validated against CUPS

**Status:** accepted · **Date:** 2026-12-17

## Context

AirPrint printers take Apple Raster (`image/urf`, "UNIR") natively, and some take it but not PWG
Raster. Apple never published a specification for URF; the de facto spec is the CUPS raster
library, which reads URF from AirPrint clients and writes it in its `CUPS_RASTER_WRITE_APPLE`
mode (CUPS `raster-stream.c`, Apache 2.0 — the same license as Platen). The format is simple:
a `UNIR` sync word, a one-off page-count block, then per page a flat 32-byte big-endian header
and a modified-PackBits bitmap. That makes it cheap to write our own encoder — far cheaper than
Samsung's SPL/QPDL, which needs a proprietary band compression (see the 2026-12-16 investigation).

## Decision

* **Pure Kotlin, no new dependencies.** `protocol/raster` gains `UrfWriter`, `UrfReader`,
  `UrfPageHeader` and `UrfColorSpace` beside the PWG ones; `backend/raster` gains `UrfBackend`
  beside `PwgRasterBackend`. The F-Droid-friendly "pure Kotlin stack" property is kept; nothing
  native, nothing GPL.
* **The encoder is byte-faithful to CUPS's writer.** The line compression is a direct port of
  CUPS `cups_raster_write()` (repeat-count byte, then modified PackBits: runs of 2..128 as
  `count-1` plus the pixel, literals as `257-count`, control 128 never emitted). Verified on the
  dev machine: for the same page content, Platen's output is byte-identical to CUPS 2.4.21's
  `rastertopwg` output — including the colour-space index byte — except for one field discussed
  below. CUPS's own reader decodes Platen's files.
* **Colour-space index follows CUPS's writer mapping:** `srgb_8` → 1 (SRGB), `sgray_8` → 0.
  CUPS writes 0 for the luminance-with-gamma space (`CUPS_CSPACE_SW`, what PWG calls `sgray_8`)
  because it maps only six spaces explicitly and falls back to 0; its reader reads 0 back as that
  space. The round trip is consistent, so Platen matches it.
* **The page-count block carries the true page count.** CUPS's reader discards the block, so its
  writer always emits 0; Platen writes the real number of pages, which is strictly more informative
  and matches how the PWG backend fills `totalPageCount`. This is the only intended difference
  from a CUPS round trip.
* **Planner order: PWG Raster, then URF, then PDF.** A printer that takes both raster formats gets
  PWG (the path with the most history); URF is what a URF-only printer gets. The IPP capability
  mapper builds the raster profile for either format, and a printer that announces `URF` in its
  PJL/IEEE 1284 languages gets `image/urf` as a supported format too.
* **URF has no per-page transform fields** (no cross-feed/feed transform, no page size or name, no
  per-page copies). Back-side orientation therefore rides on the printer's own duplex handling and
  the IPP `sides` attribute, with the same "needs a real printer to settle" caveat as
  `ManualDuplexOptions`: faces are written exactly as `RasterFaces` produced them, in the printer's
  coordinate system the planner computed.

## Consequences

* URF-only printers (older AirPrint devices) become printable; nothing changes for printers that
  take PWG Raster or PDF, because those keep priority.
* The format knowledge lives in code comments and this record; there is no vendor document to
  consult, so a future format surprise is a CUPS-version surprise. The byte-identical check against
  the installed CUPS is the regression test for that.
* SPL/QPDL (the M2070-over-USB case) remains a separate, larger decision; URF does not address it.

## Addendum 2026-12-19: URF is clipped to the printer's printable area

Hardware testing on the user's Samsung M2070 (see `docs/printers/samsung-m2070-series.md`) showed
that URF content outside the printer's declared printable area is clipped by the device itself: a
full-bleed test page printed with its edge-flush border and corner squares removed, centre content
intact. This matches CUPS's own URF handling — CUPS clips URF input to the PPD `*ImageableArea`
(A4: ~4.4 mm margins) on the way to the driver. The consequence for Platen is benign but worth
knowing: **URF content must respect the printer's unprintable margins, or it will be clipped** —
the same rule that already applies to any raster path. Platen's planner applies
`caps.unprintableMargins` on the URF path, so jobs sent through Platen already satisfy this; the
clipping only bites hand-crafted full-bleed URF files. It also explains the few-millimetre margin
difference observed between Platen's URF path and CUPS's PDF path: the two take their margins from
different sources (PPD `*ImageableArea` vs the printer's reported unprintable margins), and they
need not agree to the millimetre.

## Addendum 2026-12-20: URF over the USB printer interface

The M2070 has no IPP surface, so its only USB route is the classic printer interface. Its Device
ID names URF (`CMD:SPL,URF,...`), while PJL lists only QPDL. These changes make such printers
printable:

* **A URF job on the classic interface is the document plus the UEL end marker**
  (`UsbJobProtocol` → `UrfUsbSender`): no PJL header, no queries, no job tracking — the
  completion semantics are the classic "everything the port accepted" ones. The trailer is
  PJL's `ESC %-12345X`, deliberately: it is the one end-of-job signal every printer that
  accepts a URF job over this interface also understands, and it is what closes the job on
  the M2070 (verified on hardware). A URF job on a printer that *does* offer IPP over USB
  still goes over IPP, where the protocol tracks the job properly.
* **A printer that names no page language gets no formats.** Detect, don't assume: no Device ID
  (the request STALLs or returns nothing), or one without a command set or naming only PJL, and no
  PJL language list, yields no formats, and planning fails with its clear "accepts none of the
  formats" message. An earlier draft assumed Apple Raster in that case; it was dropped because it
  would send a guessed page language to a printer that never named one (CONTRIBUTING: "Detect,
  don't hard-code"). A printer that names URF in its Device ID or PJL gets it, marked
  `DEVICE_ID_HINT` or `REPORTED_PJL`.
* **URF on the classic interface defaults to 8-bit grey at 600 dpi.** Only for a printer that did
  report URF: when URF is the only raster
  format and neither PJL (`RENDERMODE`, `RESOLUTION`) nor a `URF:` field in the Device ID says
  anything about colour or resolution, the capabilities carry a raster profile of `sgray_8` (W8, the
  URF baseline) at 600 dpi, colour mode monochrome, all `Provenance.ASSUMED`. Sending 24-bit sRGB at
  300 dpi is wrong for a black-and-white laser; W8 is the one colour type every URF printer must
  accept, and 600 dpi is the resolution verified through CUPS on the M2070
  ([docs/printers/samsung-m2070-series.md](../printers/samsung-m2070-series.md)). A printer that
  reports colour types or resolutions (Device ID `URF:` field, PJL `RENDERMODE`/`RESOLUTION`)
  gets what it reports instead.
* **An unprobed URF job goes straight to the classic interface.** No PJL probe (Device ID, `INFO`
  queries, UEL) is run on the classic interface right before the raster; IPP over USB is still
  probed and preferred. A URF job cancelled half way is ended with the printer class `SOFT_RESET`
  on a fresh claim, then the UEL, so the printer drops the partial page instead of reading the UEL
  as pixels. Such jobs complete as "all data sent", not as confirmed by the printer.
* **The byte-identical check against the installed CUPS is now a script**
  (`scripts/urf-oracle-check.sh`): it generates two synthetic pages through Platen's `UrfWriter`,
  converts the same pixels through the local CUPS, and requires the two URF files to be identical
  byte for byte (the page-count difference is neutralised, so identity is exact). It was
  negative-tested: an injected encoder drift is caught.

## Addendum 2026-12-20 (later): no SET_INTERFACE for a single alternate 0

On Android, every URF job to the M2070 printed as text garbage, while the very same URF bytes
(the phone's captured job, sha256-identical) printed correctly from Linux `usblp`. A USB wire log
of the phone showed the job itself was right: the correct endpoint (EP2 OUT on printer
interface 1), the file starting `UNIRAST`, every transfer accepted, nothing else on the device
at the same time. The one difference from Linux was the `SET_INTERFACE` request Platen sent after
claiming the interface, for alternate 0 of an interface that has no other alternate. It resets
the endpoints' data toggles on the host; the M2070 does not reset its own, takes the job's first
packet for a repeat and drops it. That packet carries the URF framing, so the printer's
`PERSONALITY=AUTO` fell back to printing text. A test page with the request skipped printed correctly.

Decision: `HostUsbPrinterAccess` sends `SET_INTERFACE` only when there is something to select:
the wanted alternate is not 0, or the interface has more than one alternate. This is the rule
Linux `usblp` follows. It also applies when an IPP-over-USB pipe is recovered after a soft reset. IPP
over USB on a non-zero alternate, the common case, is unchanged. Android's host now treats a
claimed interface's descriptor as selected until an alternate is chosen, so transfers work
without the request. Unit tests on the simulated host cover the single-alternate, multi-alternate
and recover cases.
