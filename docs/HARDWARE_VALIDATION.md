# NekoFlash 2.0 — hardware validation

**Hardware baseline:** `v6.0.0-alpha11`, accepted 13 November 2026. The marble follow-up used signed `v6.0.0-alpha15` on 22 November 2026.

This document records physical results for the builds and device pairs listed below. The [current status](STATUS.md#development-snapshot) records automated verification of later development changes. The [EN physical ledger](testing/PHYSICAL-TEST-EVIDENCE-LEDGER-2026-11-08-EN.md) and [RU ledger](testing/PHYSICAL-TEST-EVIDENCE-LEDGER-2026-11-08-RU.md) retain the FAIL → fix → PASS chronology.

## Qualified results

| Host → target | Scope | Verdict |
| --- | --- | --- |
| POCO F7/onyx → unlocked POCO X3 Pro/vayu | ADB/Fastboot/Recovery/Sideload, real Fastboot writes, format/wipe campaign | PASS within the individual boundaries below |
| POCO F7/onyx → unlocked POCO X7 Pro/rodin | historical alpha10 ADB/Fastboot/Quick Flash/recovery campaign | PASS for documented builds |
| POCO F7/onyx → locked POCO X3 Pro/vayu | non-destructive ADB boundary/recursive transfer tests | PASS; no flash/format/unlock performed on this locked target |
| POCO X3 Pro/vayu host → POCO X3 Pro/vayu target | framework.jar Pull; repeated 128 MiB Pull/Push + SHA-256 | PASS |
| Android USB host (model unconfirmed) → POCO F5/marble | Xiaomi bootloader unlock; two successful Quick Flash writes to `recovery` with Recovery reboot | FIELD PASS for unlock and `flash:recovery`; A/B recovery writes unverified |

See the [22 November field sequence](testing/PHYSICAL-TEST-EVIDENCE-LEDGER-2026-11-08-EN.md#22-november-2026--poco-f5-marble-xiaomi-unlock-and-recovery) for the unlock state change and the Fastboot fallback when `has-slot:recovery` was unavailable.

## Final #64 format/wipe acceptance

On unlocked vayu:

- `fastboot format userdata` generated/transferred F2FS successfully.
- Android subsequently reached a fully booted state.
- `fastboot -w` erased/recreated userdata/cache and handled raw metadata as erase-only.
- a legitimate long `erase:metadata` response (~17.7 s) was waited out without resend/disconnect;
- `fastboot reboot` returned OKAY;
- the phone reached the Evolution X initial setup screen after wipe.

**Verdict: FIELD PASS.**

Earlier format/wipe failures remain historical evidence; they are not the current release verdict.

## Final #72 ADB Pull disposition

On POCO F7/onyx host, long inbound ADB traffic can intermittently fail with a real USB receive error (`EPROTO/USB_IN_FAILED`). Equivalent target/files pass on an X3 Pro host, and Legacy NekoFlash recorded the same class of intermittent onyx-host receive behavior.

Production robustness:
- large normal-Android Pull is split into 256 KiB durable ranges;
- only complete ranges are fsynced;
- a failed packet/range is not replayed blindly;
- after manual reconnect, the same Pull can resume from the durable checkpoint;
- final file publication requires source recheck and SHA-256 equality.

**Verdict:** generic Pull path FIELD PASS; POCO F7/onyx documented as a host-specific compatibility case.

Power/VBUS sensitivity is plausible field context but **not proven**, because voltage/current were not instrumented.

## Sideload boundary

Selecting a ZIP is non-mutating. Transfer starts only after explicit Start/confirmation. Transfer completion alone is not automatically an install-success verdict; Recovery evidence controls installation classification. Near-complete Recovery disconnects can correctly remain `VERIFY_PENDING`.

## Beta 1 validation queue · PR #123

**Pending.** DEV 961 predates these changes. Record the candidate SHA, build number, phone roles, OS versions and connection type. Use disposable files and a test workspace.

| Area | Action | Expected result |
| --- | --- | --- |
| Wi-Fi | Rotate during pairing. Connect, background the app and return with the network intact. Then turn Wi-Fi off. | The code is cleared on recreation. Discovery stops in the background. A real network loss clears the active state. No command is replayed. |
| Files | Transfer a small fixture over USB and Wi-Fi. Rotate while listing, reselect the same folder and compare SHA-256 on both phones. | One transfer per request. Selection stays within its session. The host copy is in `Download/NekoFlash`. |
| Terminal | Check a fresh profile and a saved size. Rotate, close and reopen. Compare `local id` and `adb shell id` separately. Exit an interactive session and cancel a harmless long command. | 10 sp on first use. Saved zoom persists. Input goes to the indicated phone. Exit and cancellation restore the prompt. |
| Diagnostics | Use fictitious IDs in RU and EN. Compare the share copy, raw ZIP, copied selection and Copy all. Simulate a write error with a test storage provider. | The share copy masks identifiers. Raw data stays intact. Clipboard text matches the requested range. Storage failure shows one localized notice without a crash. |
| Recovery | Use a simulated 100% transfer checkpoint and an expired ZIP grant. In Quick Flash select an exact partition and switch back without writing. | One interruption notice, no replay. Expired access requires reselecting the ZIP. The slot choice returns on an ordinary partition. |
| Resources | Profile the same long terminal session and large log share on DEV 961 and the candidate. Record peak heap and frame delays with the terminal open and closed. | Report measurements and investigate regressions. Confirm the retained lines and final log records match the fixture. |

## Qualification rule

A PASS is scoped to the tested device, firmware, build and operation. Do not generalize one phone's result to every USB controller/bootloader. Do not rerun destructive scenarios merely to reproduce already accepted evidence unless code/hardware scope changes.
