# 0014. PCL XL (PCL 6) as a raster format for lasers without PDF

**Status:** accepted · **Date:** 2026-12-21

## Context

Many laser printers, especially cheaper ones and those on a USB cable, take PCL 5 and PCL XL (also called
PCL 6) but no PDF, no PWG Raster and no Apple Raster. Platen could plan nothing for them: the planner's raster
route needs a format Platen can write, and the PJL route sent PDF, PostScript or PCL 5 only, none of which
Platen produces. PCL XL is documented by HP (*PCL XL Feature Reference, Protocol Class 2.0*), so it can be
written from the specification. The free interpreter, GhostPCL, is AGPL (ADR 0001 rules out copying it).

## Decision

Platen writes PCL XL only as raster pages, on the same banded rasteriser the other raster backends use: one
session at the job's resolution (`UnitsPerMeasure` = dpi), and per face one page whose 8-bit grey or RGB pixels
are painted at one pixel per user unit with the source-copy ROP. White is not sent: the page starts white, so
only bands of rows that are not all white (short white gaps folded in, at most 4 MiB of pixels) become images, each
placed by `SetCursor` and sent as exactly one `ReadImage` block. Rows are padded to four bytes; each band is
compressed with `eRLECompression` (PackBits, runs never crossing a row) and with `eDeltaRowCompression`, and the
smaller goes out. Delta rows are protocol class 2.1, so the stream header says `2;1`; a switch in the backend
writes pure class 2.0 (PackBits only) for older printers. One block per image means the delta seed, zero at the
start of an image, never has to carry over between blocks. Paper sizes
PCL XL names (Letter, Legal, A4, Executive, Ledger, A3) are sent by name, others as `CustomMediaSize` in inches.
Printer duplex is `DuplexPageMode` and `DuplexPageSide`; the printer turns the back itself, so the planner
applies no PWG back-side transform. Copies, trays and output bins stay in the PJL header or IPP attributes, so a
count is never applied twice. No vector graphics, fonts or JPEG are written.

A printer is taken to accept PCL XL when its Device ID or PJL `LANGUAGES` names `PCLXL` (or `PCL6`), or its IPP
`document-format-supported` lists `application/vnd.hp-pclxl`. PCL XL is the last raster choice: every other
raster format Platen writes, and the PDF of page images, comes first, because they are better tried. For a PJL printer that
takes no PDF, the raster profile is grey at 300 and 600 dpi unless PJL reports colour or resolutions, marked as
assumed; a wrong resolution only costs sharpness, since the image is scaled to the page.

## Consequences

* Laser printers that speak only PCL can print every document Platen can render, with all the layout settings
  the raster route offers.
* Pages are images, so files are larger than vector PCL and text is not sharper than the chosen resolution.
  Skipping white and delta rows keep documents small; photos stay large, since only lossless compression is
  used. JPEG (`eJPEGCompression`) could shrink them, at the price of artefacts on text and an own JPEG encoder
  (Android has no `javax.imageio`).
* **Not yet tested on a printer.** The writer is checked byte for byte against the feature reference, round-trip
  tested by Platen's own reader, and rendered pixel for pixel (within one level of colour rounding) by GhostPCL,
  run only as an external tool (`PLATEN_GPCL6`, see DEVELOPMENT.md). Real firmware may be stricter about
  details GhostPCL forgives, such as the error report mode, custom paper sizes or many images on one page. A
  printer set to skip blank pages would drop the empty padding back of a duplex job, which carries no image.
