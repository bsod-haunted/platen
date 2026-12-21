# Architecture decision records

Short notes on decisions that are expensive to reverse, written when they are made. Format: context,
decision, consequences. A superseded record stays in the folder with its status changed.

| # | Decision | Status |
|---|---|---|
| [0001](0001-apache-2-license.md) | License the project under Apache-2.0 | accepted |
| [0002](0002-job-protocol-and-transport-are-separate-layers.md) | Separate job protocol from transport | accepted |
| [0003](0003-one-ipp-stack-over-many-carriers.md) | One IPP stack over TCP, TLS and USB; IPP-first capability detection | accepted |
| [0004](0004-no-telemetry-no-account-no-ads.md) | No telemetry, no account, no ads, no off-device traffic | accepted |
| [0005](0005-namespace-and-application-id.md) | Package namespace and application id | accepted |
| [0006](0006-build-baseline.md) | Build baseline and pinned versions | accepted |
| [0007](0007-own-ipp-client.md) | Write our own IPP client instead of depending on jipp | accepted |
| [0008](0008-rendering-and-pdf-handling.md) | Rendering, layout and PDF handling | accepted |
| [0009](0009-usb-routes-and-honest-job-tracking.md) | USB routes (IPP over USB first, PJL fallback) and honest job tracking | accepted |
| [0010](0010-pdf-from-page-images.md) | A PDF made of page images for printers without raster formats | accepted |
| [0011](0011-encrypted-printer-credentials.md) | Printer credentials are stored encrypted with the Android Keystore | accepted |
| [0012](0012-system-print-service.md) | System print jobs run through Platen's own pipeline | accepted |
| [0013](0013-apple-raster-urf.md) | Apple Raster (URF) is written by our own encoder, validated against CUPS | accepted |
| [0014](0014-pcl-xl-raster.md) | PCL XL (PCL 6) as a raster format for lasers without PDF | accepted |
