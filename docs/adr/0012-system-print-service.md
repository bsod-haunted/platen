# 0012. System print jobs run through Platen's own pipeline

**Status:** accepted · **Date:** 2026-12-16

## Context

Milestone M5 asks that Platen's printers appear in Android's system print dialog, so any app can
print through them. The framework hands a `PrintService` each job as a PDF through a non-seekable
pipe and expects the service to report progress and end states back as framework job states.

Platen already has a complete document pipeline: `DocumentOpener` (pipe or content URI → seekable
file), the planner (page selection, scaling, imposition against the printer's real capabilities),
and `JobManager` (render, convert, send, follow, manual duplex). A system print job should get
exactly that treatment — reimplementing any of it inside the service would mean two pipelines to
keep in sync.

## Decision

* The service is a thin adapter, not a second pipeline: it reads the framework job on the main
  thread (`SystemPrintRequest` extracts plain values), bridges the pipe into `DocumentOpener`,
  probes the printer, plans, and hands the job to `JobManager` — the same entry point the app's own
  UI uses. Framework job states follow Platen's job events: completed → complete, canceled → cancel,
  failed/detached → fail. Progress and the manual-duplex wait are bridged too (`setProgress`,
  `block`/`start`), so the system dialog shows what is happening.
* Every framework printing object enforces the main thread (`PrintJob` methods, and the discovery
  session's mutators), so the service reads framework state there and only plain values cross to the
  background; end states are posted back. The mapping from framework requests to `PrintSettings`
  (`SystemPrintRequest.toPrintSettings`) is pure and unit-tested.
* Discovery is deterministic: whatever is in the printer store is what the system offers, no mDNS in
  the service. Each printer is probed when discovery starts, so the system dialog learns the
  printer's real capabilities — the framework only lets a printer be printed to when it carries
  capabilities, and a printer that cannot be reached is reported unavailable rather than hidden.
* The framework can express copies, page ranges, duplex, colour and paper size; those are mapped, and
  everything else (tray, n-up, booklet, margins) keeps Platen's defaults. A system job is a plain job:
  there is no inline way to re-authenticate or change settings from another app's print dialog, and
  that is accepted for now.
* The system's "Add printer" screen lists every enabled print service with a subtitle: services that
  declare an *add-printers activity* in their print-service meta-data (`android:addPrintersActivity`
  in `res/xml/print_service.xml`) say "Select to add printer" and launch it on tap; services without
  one say "Cannot add printers" and ignore taps. Platen declares one (`AddPrintersActivity`): an
  exported trampoline that opens the app's own add-printer dialog, so users can add printers straight
  from the system screen. The spooler only starts exported activities, hence the export.

## Consequences

* A system job is limited to what `PrintSettings` can express; a printer that needs tray selection or
  n-up still gets those from Platen's own UI (open the app and print there).
* Platen's single-job rule applies to system jobs too: a second job from another app fails with
  "a print job is already running in Platen" until the first finishes.
* Manual duplex for a system job waits for the paper to be turned over, like an app job does; the
  foreground notification carries the reload prompt, and confirming it in Platen resumes the job.
* The framework's page ranges are 0-based inclusive while Platen's are 1-based; the translation is
  unit-tested, including the `Integer.MAX_VALUE` "all pages" sentinel.