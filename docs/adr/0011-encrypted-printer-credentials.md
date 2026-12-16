# 0011. Printer credentials are stored encrypted with the Android Keystore

**Status:** accepted · **Date:** 2026-12-15

## Context

A print server can demand credentials (CUPS with `AuthType Default`, an office queue with a shared
password). Platen stores them per printer so the user does not re-type them on every job. The first
implementation kept them in the clear in the app-private `printers.json`: the app is sandboxed and
`android:allowBackup="false"`, but "only the app can read the file" is a weaker guarantee than it
looks — any process running as the same user (a rooted device, `adb backup` on older versions, a
forensic image) can read the bytes, and the JSON is trivially parsed.

## Decision

* The printer list, credentials included, is stored encrypted at rest with a key in the Android
  Keystore (AES-256-GCM, via the platform API — `KeyStore` + `Cipher`, no extra dependency). The key
  is non-exportable and hardware-backed where the device has one, so a copy of the file cannot be
  decrypted anywhere else. The file format is `[12-byte GCM IV][ciphertext]`, with a fresh IV per
  write.
* The platform Keystore is used directly rather than through the AndroidX `security-crypto` wrapper,
  whose 1.1.0 release deprecated all of its APIs "in favour of existing platform APIs and direct use
  of Android Keystore". This keeps the dependency count unchanged and F-Droid-eligible
  (see [0004](0004-no-telemetry-no-account-no-ads.md)).
* On first run after the upgrade, the plain `printers.json` written by older versions is migrated
  into the encrypted store and the plain file is deleted, so credentials never linger in the clear.
* `android:allowBackup="false"` stays: the encrypted list is never copied to cloud backup either.

## Consequences

* Credentials are lost when the app is uninstalled or its data is cleared — as is the whole printer
  list. The user re-enters them when re-adding a printer that asks. There is no recovery path, by
  design: that is the point of a non-exportable key.
* An attacker with root on the device can still *use* the key while the app runs, but cannot read the
  file at rest. The realistic threats (other apps, backups, filesystem extraction) are covered.
* The migration runs once, on the first launch after the upgrade; it is invisible to the user.