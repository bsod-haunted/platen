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
session at the job's resolution (`UnitsPerMeasure` = dpi), and per face one page holding one 8-bit grey or RGB
image as large as the sheet, placed at the top left at one pixel per user unit. Image rows are padded to four
bytes and sent in blocks of 64 rows with `eRLECompression` (PackBits), runs never crossing a row. Paper sizes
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
  RLE keeps white space cheap; DeltaRow (protocol class 2.1) or JPEG could shrink photos later.
* **Not yet tested on a printer.** The writer is checked byte for byte against the feature reference, round-trip
  tested by Platen's own reader, and rendered pixel for pixel (within one level of colour rounding) by GhostPCL,
  run only as an external tool (`PLATEN_GPCL6`, see DEVELOPMENT.md). Real firmware may be stricter about
  details GhostPCL forgives, such as the error report mode or custom paper sizes.
