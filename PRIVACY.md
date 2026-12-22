# NekoFlash Privacy Note

This document describes the current NekoFlash source tree. It is not a substitute for a jurisdiction-specific store privacy policy.

## Local operations

ADB, Fastboot, USB discovery, file transfer, flashing, Sideload, diagnostics and command execution can operate between the Android host running NekoFlash and the USB-connected target. The development source also supports ADB over Android 11+ Wireless debugging. It connects directly to the selected target using local network discovery or an address and port entered by the operator.

The current source tree contains no analytics, advertising or third-party crash-reporting SDK.

## Wireless debugging

NekoFlash uses the pairing code as the shared secret in Android's authenticated pairing exchange. The dialog draft can contain an address, ports and service name. It excludes the six-digit code. App-private preferences remember the most recent paired or connected service name, which can include a device serial number. Reconnection uses a current discovery result and requires a tap. The paired host identity persists in the app-private directory so that the target can authorize later connections.

## Xiaomi / Mi Unlock

The optional Xiaomi workflow requires network access to official Xiaomi account/unlock endpoints used by the implementation.

WebView authentication cookies and session values can persist across Back/cancel and future launches. Valid existing cookies may be reused. **Back/cancel is not Logout.** The explicit Logout action clears WebView cookies.

Use Logout on a shared host phone or whenever the Xiaomi session must be removed.

NekoFlash does not operate its own account/telemetry backend.

## Files and raw diagnostics

NekoFlash uses shared storage/workspace paths for firmware, imported files, logs and diagnostic exports. Raw evidence under paths such as `/sdcard/Download/NekoFlash/` can contain commands, device properties, filenames, USB identifiers, Wireless debugging endpoints and operation results.

Shared storage is not app-private. Other applications with sufficient storage access may read those files. Do not publish raw logs/screenshots without review.

The project intentionally preserves full raw technical evidence for professional recovery. Raw logs are not silently shortened or sanitized.

## Sanitized/shareable copies

Sanitized export is a separate copy. It masks structured device/account identifiers, sensitive device properties, known private/shared paths and explicit `adb -s SERIAL` / `fastboot -s SERIAL` selectors.

In the Beta 1 development branch, the log share action grants read access to a filtered copy in the app cache. The full diagnostic ZIP still contains raw files and is saved to a destination you select. Review any copy before sending it. Arbitrary command output may contain personal data even after filtering.

## Clipboard

The development build marks terminal copies and diagnostic text copied through the app’s copy controls as sensitive. The copied text remains readable when pasted and may include identifiers or secrets. NekoFlash does not schedule clipboard deletion.

The signed alpha11 APK predates the post-release selector-specific sanitizer hardening; alpha11 users should manually review even sanitized output.

## ADB identity

The USB and Wireless debugging ADB host keys are separate PKCS#8 identities in app-private storage. New private-key publication uses same-directory staging, owner-only permissions, fsync and atomic rename. Existing corrupt identity is preserved instead of silently rotated.

## Permissions

The application requests the Android permissions needed for USB/long-running operations, notifications, network access for Wireless debugging and optional Xiaomi login, and broad storage access for the professional firmware/diagnostic workflow. It does not request contacts, SMS, microphone, camera, phone or location permissions.

See [docs/SECURITY.md](docs/SECURITY.md) and [docs/PROFESSIONAL_RECOVERY_POLICY.md](docs/PROFESSIONAL_RECOVERY_POLICY.md).
