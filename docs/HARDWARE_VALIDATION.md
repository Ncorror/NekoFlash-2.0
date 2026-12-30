# NekoFlash 2.0 — hardware validation

**Hardware baseline:** `v6.0.0-alpha11`, accepted 13 November 2026. The marble follow-up used signed `v6.0.0-alpha15` on 22 November 2026.

This document records physical results for the builds and device pairs listed below. The [current status](STATUS.md#development-snapshot) records automated verification of later development changes. The [EN physical ledger](testing/PHYSICAL-TEST-EVIDENCE-LEDGER-2026-11-08-EN.md) and [RU ledger](testing/PHYSICAL-TEST-EVIDENCE-LEDGER-2026-11-08-RU.md) retain the FAIL → fix → PASS chronology.

## Terminal preview 973 · 20 December 2026

Android 16 host and POCO X3 Pro on Android 12. USB ADB → bootloader Fastboot → ADB completed. The session journal retained the sequence through line 150. After local authorization, the interactive su session exited with code 0. No in-session UID measurement was captured. A second Enter during a long command lost the draft on this build.

Recheck the next preview on hardware with the same keyboard. Hide the IME, tap an output row and then try dragging and selecting text. Test portrait and landscape with both key sets. Run a silent command, type a second line, interrupt with Ctrl+C, and confirm the draft waits for Enter. Check Ctrl+C inside sh and adb shell separately. Confirm the next prompt still belongs to the same shell and that the running route matches ADB or Fastboot during a reboot.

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
- large normal-Android Pull starts with a 256 KiB durable range, then uses ranges up to 4 MiB on USB; Wi-Fi retains 256 KiB verified ranges; legacy aligned checkpoints remain readable;
- verify each shell EXIT and exact byte count before syncing data. An atomic, synced 16-byte cursor marks the first range, periodic durable positions, the final range and the last confirmed range on an orderly interruption. On Wi-Fi, group up to 15 verified 256 KiB ranges per metadata sync: an abrupt process death can replay at most 3.75 MiB, never promote an unconfirmed tail;
- a failed packet/range is not replayed blindly;
- after manual reconnect, the same Pull can resume from the durable checkpoint;
- final file publication requires source recheck and SHA-256 equality.

**Verdict:** generic Pull path FIELD PASS; POCO F7/onyx documented as a host-specific compatibility case.

Power/VBUS sensitivity is plausible field context but **not proven**, because voltage/current were not instrumented.

## Sideload boundary

Selecting a ZIP is non-mutating. Transfer starts only after explicit Start/confirmation. Transfer completion alone is not automatically an install-success verdict; Recovery evidence controls installation classification. Near-complete Recovery disconnects can correctly remain `VERIFY_PENDING`.

## Beta 1 validation queue · PR #123

**DEV 968 · 19–20 December 2026** · [661a0f6](https://github.com/Ncorror/NekoFlash-2.0/commit/661a0f6b3cec5e60b69b8ded86f0755dd5a31024) · POCO F7 (Android 16) → POCO X3 Pro (Android 12). The [merge](https://github.com/Ncorror/NekoFlash-2.0/commit/ded05ff9e49046b34814b2e7f331c9cfa37c08d2) retains the same source tree.

- The local shell retained its variable across two reads and exited with code 0. Both 20-second sleeps were interrupted. A new local command returned a ready marker 6 and 7 seconds after the respective starts, including user interaction. These times do not measure cancel latency. The 220-line fixture displayed 200 lines, a truncation warning and the next command's response.
- Local and remote IDs and models matched the intended devices. Local SU returned UID 0. Remote SU returned 127 with an unavailable executable. Interactive ADB returned to the local prompt after exit.
- The Wi-Fi transfer fixture had identical SHA-256 values on the host, on the target and in the downloaded workspace copy. The tester confirmed intentionally disabling wireless connectivity. A command was rejected while offline and the new command worked after reconnection.
- The tester reported USB transfer and operation in the background working. The USB log is pending. No new flashing, wipe or unlock result is inferred from this run.

**Remaining coverage.** Review layout with the keyboard open, check both themes, verify diagnostic sharing and recovery, and compare the USB evidence once available. The table defines the full test scope. Use disposable files and a test workspace.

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
