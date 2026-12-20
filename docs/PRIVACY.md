# Privacy

Platen is a printing tool. It is designed so that it *cannot* leak what you print.

* **No account.** There is nothing to sign up for or sign in to.
* **No telemetry, analytics or crash reporting.** Not by default, and there is no hidden switch. If a
  future version ever offers opt-in diagnostics, it will be off, local-first and documented here first.
* **No ads, no trackers, no third-party SDKs** that talk to the internet.
* **No network access except to your printer.** Platen connects only to printers on your local network
  (discovered by mDNS or typed in by you) or plugged in by USB. It does not contact any server run by
  the project.
* **Your documents stay on your device** until you send them to your printer. Temporary files used while
  printing are deleted afterwards.
* **Printer credentials are encrypted at rest.** If a print server asks for a username and password,
  they are stored in the printer list encrypted with a key in the Android Keystore (AES-256-GCM,
  using the platform Keystore API directly — no extra dependency). The key is non-exportable and
  hardware-backed where the device has one, so a copy of the file cannot be read anywhere else.
  App backups are off, so nothing is copied to the cloud. Uninstalling the app or clearing its data
  destroys the key and the saved credentials; you re-enter them when you re-add the printer. There is
  no recovery path, by design. See [ADR 0011](adr/0011-encrypted-printer-credentials.md).
* **Diagnostic reports are manual.** The *Diagnostics* button (on the home screen, and after a failed job)
  opens the system share sheet with a text report: the app and Android version, the phone model, the
  descriptors of USB printers that are plugged in (vendor and product id, interface classes, endpoints)
  and a short in-memory log of what Platen asked the printer and what it answered. Document names, network
  addresses and serial numbers are never put in it. The log lives only in memory. Nothing is sent
  anywhere by the app; you decide whether to share it and with whom.
* **Debug builds are the one exception, for developers.** A debug build (built from source, never the
  released app) writes a USB wire log, capped at 1 MiB, to the app's own storage, and can keep copies
  of the last 3 printed documents for comparison, but only after a developer switches that on with adb.
  See [DEVELOPMENT.md](DEVELOPMENT.md#debug-builds-usb-wire-log-and-job-capture). Release builds do
  neither.

Android permissions the app asks for, and why:

| Permission | Why |
|---|---|
| Internet / network state | Talk to printers on your local network |
| Multicast (Wi-Fi) | Find printers announced by mDNS |
| USB host (optional hardware feature) | Talk to a printer plugged in with a cable |

The source is open under Apache-2.0: you can check all of this.
