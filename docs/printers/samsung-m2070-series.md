# Samsung M2070 Series

Monochrome laser, SPL/QPDL over USB (printer class, interface 1, `usblp`). The user's unit is the
**USB-only version** — no network interface, no IPP endpoint of its own. A wireless variant of the
M2070 exists that speaks AirPrint. Tested 2026-12-19 with a real unit over USB on the dev machine
(CUPS 2.4.21, queue `M2070-Series`, PPD filter chain `application/vnd.cups-raster 0 rastertospl`).

## How a client discovers this printer (USB-only case)

The unit's two USB interfaces are: interface 0, vendor-specific class (255/255/255) with bulk OUT
EP4 + IN EP3 — Samsung's status/counter channel; interface 1, printer class 7/1/2 with bulk OUT EP2
+ IN EP1 — the raw byte stream `usblp` binds to. There is **no IPP-over-USB (1284.4) interface**,
so there is nothing to probe via IPP: no `Get-Printer-Attributes`, no `urf-supported`, no
`media-col-database`, no margins. Capability advertisement on this transport is the **IEEE-1284
device-ID string** (`MFG:`/`MDL:`/`CMD:` fields) read over a USB class control request; macOS
detects USB printers via IOKit class matching and consults its profile/quirk databases by VID/PID
(`04e8:3469`). The AirPrint `_universal` DNS-SD subtype and its `URF=`/`pdl=` TXT keys apply only
to the network variant. Apple's public AirPrint compatibility list is model-level only
("is model X AirPrint?") — it carries no per-device capabilities and no margins; the authoritative
per-device source (margins included) is the printer's own IPP `media-col-database`, which this
transport cannot provide.

The captured IEEE-1284 device-ID string (read from the kernel's `usblp` sysfs attribute, since the
firmware STALLs a direct userspace GET_DEVICEID control request) is:

```
MFG:Samsung;CMD:SPL,URF,FWV,PIC,EXT,SPDS;MDL:M2070 Series;CLS:PRINTER;CID:SA_SPLV3_BW;MODE:SCN,SPL3,R000105,SCP;STATUS:BUSY;
```

The `CMD:` field advertises `URF` next to `SPL` — the firmware claims URF as a supported language
over USB, matching the observed behaviour (raw URF bytes on the printer-class stream print). This
is the string a Mac's IOKit/profile lookup would match on; Apple's public compatibility list is
not needed to know the printer takes URF.

## Verified

* **The firmware accepts Apple Raster (URF) directly over the USB printer-class interface.**
  Writing a Platen-produced URF file (`UNIR` sync + page-count block + 32-byte page header +
  modified-PackBits bitmap) straight to `/dev/usb/lp0`, bypassing CUPS entirely, made the printer
  render it: the centre cross printed at exactly the right geometry. The USB interface is a plain
  byte stream (printer class 7, subclass 1, protocol 2); the firmware recognises the URF framing
  without any SPL/PJL wrapper. The AirPrint-capable wireless variant presumably meets URF over
  IPP; the same firmware family parses it on USB too.
* **URF content is clipped to the printer's printable area.** The PPD declares
  `*ImageableArea A4: "12.5 12.5 582.5 829.5"` (~4.4 mm margins). A full-bleed test page
  (border rectangle flush at the paper edge, corner squares in the margins) printed with the
  border and corner squares **removed** and only the centre cross surviving — the same clip CUPS
  applies to URF input. Content inside the printable area prints correctly.
* **End of job: the PJL Universal Exit Language sequence.** After a raw URF write the printer stays
  in "printing" state indefinitely (it waits for a job terminator that a normal CUPS job would
  carry). Appending the UEL — bytes `1B 25 2D 31 32 33 34 35 58` (`ESC %-12345X`) — returns the
  printer to the correct idle state. This is the same terminator `splix` emits after the SPL page
  footer. A bare `0x0C` is **not** the marker: in the SPL protocol `0x0C` is the band-record type
  byte, and in URF mode it would be read as a line repeat count.
* **The URF path through CUPS is geometrically correct.** Byte-level comparison of
  `cupsfilter` output for URF vs PDF input: identical raster dimensions (4752×6807 @ 600 dpi),
  identical headers; the only differences are the ImageableArea clip (above) and Ghostscript
  anti-aliasing on the PDF path. Platen's URF output is byte-identical to CUPS 2.4.21's
  `rastertopwg` output except for the deliberate page-count block (ADR 0013).

* **URF over USB from Android works — without `SET_INTERFACE` on the printer interface**
  (2026-12-20, POCO F1 / LineageOS, Platen debug build with a USB wire log). Platen used to claim
  interface 1 and then select its alternate 0 with `SET_INTERFACE`, although the interface has no
  other alternate. Every such job printed as text garbage. The same URF file printed correctly
  from Linux `usblp`, which sends no `SET_INTERFACE` for a single-alternate interface. With the
  request skipped, the phone's page printed correctly. Explanation: `SET_INTERFACE` resets the
  endpoints' data toggles on the host; this firmware evidently does not reset its own, takes the
  next packet for a repeat, acknowledges and drops it. That packet is the first 512 bytes of the
  job — `UNIRAST`, the page count and the page header — so the printer never sees the URF
  framing. Platen now selects an alternate only when the interface has several, or the wanted one
  is not 0 (`HostUsbPrinterAccess.needsAlternateSelection`).
* **Why the garbage is text: `PERSONALITY=AUTO` with a PCL symbol set of PC-8.** PJL
  `INFO VARIABLES` reports `PERSONALITY=AUTO` (choices SMART, QPDL) and `LPARM:PCL SYMSET=PC8`;
  data the auto-switch does not recognise is printed as plain text in that code page (CP437
  glyphs). `INQUIRE PERSONALITY` answers `AUTO`, `DINQUIRE LANGUAGE` answers `"?"`.
* **PJL and the Device ID disagree about languages.** `INFO CONFIG` lists only
  `LANGUAGES [1 ENUMERATED] QPDL`, while the Device ID's `CMD:` lists `SPL,URF,...`. URF is
  accepted anyway, so the Device ID is the field to trust for URF; the PJL language list must not
  veto it.
* **`GET_DEVICE_ID` does not STALL on Android.** The class request (`0xA1`, request 0, wIndex
  `interface << 8 | alternate`) returns the full Device ID for both interface 0 and interface 1
  (125–126 bytes; `STATUS:MPS` in power save, `STATUS:BUSY` while working). The STALL seen on
  Linux came from a userspace request while `usblp` was bound to the device; why it failed there is
  not known.

## Inferred

* The firmware's URF support is the same code path the AirPrint network stack uses; USB and IPP
  differ only in transport. If that holds, a URF-only AirPrint printer would accept Platen's URF
  over IPP with no conversion at all.
* The clip is applied against the driver/PPD-declared printable area, not against physical paper
  limits, so it may vary per driver configuration.

## Unknown / to prove on real hardware

* Duplex orientation for URF (no per-page transform fields; rides on the printer's own handling —
  needs a duplex-capable URF printer or this unit's duplex tray if it has one).
* Whether the USB-side URF acceptance is universal across the M2070 firmware line or specific to
  this unit.
* Whether sending URF over the *network* variant (IPP/AirPrint) works identically — untested; this
  unit is USB-attached.

## Checklist for future work

- [x] URF accepted over USB printer-class interface (2026-12-19)
- [x] ImageableArea clipping behaviour documented (2026-12-19)
- [x] EOJ marker identified: PJL UEL `ESC %-12345X` (2026-12-19)
- [x] USB discovery mechanism documented: IEEE-1284 device-ID string, no IPP surface (2026-12-20)
- [x] IEEE-1284 device-ID string captured (2026-12-20): the firmware advertises URF —
      `MFG:Samsung;CMD:SPL,URF,FWV,PIC,EXT,SPDS;MDL:M2070 Series;CLS:PRINTER;CID:SA_SPLV3_BW;`
      `MODE:SCN,SPL3,R000105,SCP;STATUS:BUSY;`. The `CMD:` field lists `URF` alongside `SPL`,
      so the advertisement matches the observed behaviour (URF accepted on the raw printer-class
      stream). A Mac's IOKit/profile lookup would match on this string. Note: the kernel's `usblp`
      driver exposes the same string at
      `/sys/bus/usb/devices/<dev>:1.1/ieee1284_id`; a direct userspace GET_DEVICEID control
      request is STALLed by the firmware (EPIPE), so read it from sysfs instead.
- [x] URF over USB from Android (2026-12-20): prints once no `SET_INTERFACE` is sent for the
      single-alternate printer interface; the request made the printer drop the job's first packet
- [ ] SPL/QPDL backend decision (post-M6): pure-Kotlin QPDL encoder vs shelling out to GPL splix
- [ ] Duplex orientation test when a duplex-capable URF printer is available
