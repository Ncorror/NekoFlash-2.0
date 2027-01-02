# NekoFlash 2.0 — hardware validation

## Beta 2

[Automated checks](STATUS.md) cover the release build and emulators. No new physical-device result is recorded for beta2. Earlier measurements below apply to the named builds only.

## Beta 1 field evidence

| Build | Confirmed | Boundary |
| --- | --- | --- |
| #1039 | USB Push completed with 5,368,709,120 bytes. The Wi-Fi interruption produced one message. After reconnection the destination directory had no partial target. | The operator cancelled the 5 GiB Pull. The remote digest alone does not establish a round trip. |
| #1046 | USB Pull of 268,435,456 bytes completed. Both phones and the built-in check reported SHA-256 `a6d72ac7690f53be6ae46ba88506bd97302a093f7108472bd9efc3cefda06484`. The tester also reported successful Fastboot flashing. | Progress showed 8–10 MiB/s on this connection. The report does not qualify every slot, bootloader or device. |

Keep full 5 GiB Pull, wireless resume and Sideload installation open for this revision. See [current release and CI](STATUS.md).

## Earlier device evidence

The November baseline used Alpha11 and the POCO F5 follow-up used Alpha15. The [English](testing/PHYSICAL-TEST-EVIDENCE-LEDGER-2026-11-08-EN.md) and [Russian](testing/PHYSICAL-TEST-EVIDENCE-LEDGER-2026-11-08-RU.md) ledgers preserve the original results.

## Terminal preview 973 · 20 December 2026

Android 16 host and POCO X3 Pro on Android 12. USB ADB → bootloader Fastboot → ADB completed. The session journal retained the sequence through line 150. After local authorization, the interactive su session exited with code 0. No in-session UID measurement was captured. A second Enter during a long command lost the draft on this build.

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

## Historical checks · PR #123

**DEV 968 · 19–20 December 2026** · [661a0f6](https://github.com/Ncorror/NekoFlash-2.0/commit/661a0f6b3cec5e60b69b8ded86f0755dd5a31024) · POCO F7 (Android 16) → POCO X3 Pro (Android 12). The [merge](https://github.com/Ncorror/NekoFlash-2.0/commit/ded05ff9e49046b34814b2e7f331c9cfa37c08d2) retains the same source tree.

- The local shell retained its variable across two reads and exited with code 0. Both 20-second sleeps were interrupted. A new local command returned a ready marker 6 and 7 seconds after the respective starts, including user interaction. These times do not measure cancel latency. The 220-line fixture displayed 200 lines, a truncation warning and the next command's response.
- Local and remote IDs and models matched the intended devices. Local SU returned UID 0. Remote SU returned 127 with an unavailable executable. Interactive ADB returned to the local prompt after exit.
- The Wi-Fi transfer fixture had identical SHA-256 values on the host, on the target and in the downloaded workspace copy. The tester confirmed intentionally disabling wireless connectivity. A command was rejected while offline and the new command worked after reconnection.
- The tester reported USB transfer and operation in the background working. This record has no USB log for #968. No new flashing, wipe or unlock result is inferred from this run.

## Qualification rule

A PASS is scoped to the tested device, firmware, build and operation. Do not generalize one phone's result to every USB controller/bootloader. Do not rerun destructive scenarios merely to reproduce already accepted evidence unless code/hardware scope changes.

## Experimental preview — combined G1 / selection feedback / G2 acceptance

The owner has deferred physical acceptance of stages 2.2 and 2.2.1 to a combined pass. The following checklist is **NOT RUN** on physical hardware. Use the exact candidate APK and record its SHA-256, host/target model and OS, transport, result and relevant diagnostics. Do not mix the installed primary release and preview in the same shared workspace at the same time. Existing field results above remain scoped to their original builds.

| Group | Check | Acceptance evidence |
| --- | --- | --- |
| A — no second device | Select an ordinary archive renamed as an image, or a recognized incompatible image, in the relevant converter. Rotate, background, clear, cancel picker, and select the valid replacement. | Persistent readable cause/action, same URI only when explicitly switching mode, no revival after clear, correct enabled state; verify RU/EN and one compact landscape or large-font configuration. |
| A — no second device | Reopen the preview after a normal exit and a system force-stop; do not start an operation automatically. | No stale active operation; history is evidence, not an instruction to resume. If a valid inventory receipt exists, it is historical rather than current-device authority. |
| B — connected target, read only | On the known Fastboot target, run explicit inventory refresh in GUI and terminal while the other request is still in progress. Inspect cached inventory afterward. | Exactly one admitted refresh, other request rejected while busy; cache view does not send requests; one coherent operation result; incomplete and unavailable outcomes are not success. |
| B — connected target, read only | While inventory is active, cancel, rotate/background, or disconnect in separate brief trials. Once the old work drains, reconnect the same target; if another target is available, check its new session. | No late result used for a replacement connection; one foreground operation; no automatic retry/read on reconnect; no false success. Check the persisted outcome after reopening. |
| B — connected target, read only | Verify existing ADB shell and short integrity-checked Pull smoke only if the transport/lifecycle is in scope for the exact candidate. | Original SHA and destination match, cancellation and reconnection still work; no write to the target is needed. Full >4 GiB Pull remains separate and open. |
| C — real device mutations | Previously tested write behaviors, exact target/slot confirmation, partial queue, Sideload verdict and reboot acceptance. | Deferred to a separately approved physical test campaign. Do not use the G2 synthetic evidence tests as qualification for write operations. |

Do not duplicate the prior successful converter 5 GiB, TLS, or flash tests solely because the preview was rebuilt. Addressed regressions and changed dependencies determine any additional checks. Save sanitized diagnostics; do not publish raw authentication tokens or personal identifiers.

### Stage 3.1 additions to the same deferred acceptance campaign

Do not repeat unrelated physical write, TLS, converter or ADB transfer cases. Use the same exact preview APK and separate test workspace.

- **No target:** select a fresh synthetic 4 KiB input via the Android file picker, calculate SHA-256 without an expected digest (computed, not verified), then compare the independently supplied digest (match) and one different valid digest (mismatch). Check clear/replace and picker cancellation, rotate/background during one larger read, cancel once and then explicitly start a new read. No output image is created; the original stays unchanged. `scripts/nf-stage31-offline.sh` prepares the files and independent reference checksums locally, without any device operation.
- **No target:** open the recent operation history after a completed or interrupted read; compare type, time (where available), count and computed/match/mismatch/unknown classification. Exit or force-stop the preview once only on a test device, then open history. It must not restart the old read. Real Android process death is also exercised by CI at two controlled milestones; it is not evidence about physical-device throughput.
- **Connected target, read only:** combine the existing G1 inventory GUI/terminal contention, cancel/reconnect check with a local hash request attempted while the inventory owns the admission. One active typed operation, no repeated device requests, no stale result from a replacement connection. Check that the retained inventory receipt remains accessible after a local hash.
- **Writes:** all separately approved physical write checks remain open and are not part of this stage. No new read evidence authorizes modifying a target.
