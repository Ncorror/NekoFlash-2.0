> **Archived · Swordfish / «Рыба-меч»** — [Candidate 1 results and limitations](docs/STATUS.md). Reference only. No further development or merges from this branch. See [main](https://github.com/Ncorror/NekoFlash-2.0/tree/main) for the released product and [next](https://github.com/Ncorror/NekoFlash-2.0/tree/next) for new development. The original README follows.

# NekoFlash 2.0

<p align="center"><a href="https://ncorror.github.io/NekoFlash-2.0/"><img src="docs/assets/nekoflash-beta1-en-dark.webp" width="960" alt="NekoFlash 2.0 — Android flashing over USB OTG, without a PC"></a></p>

<p align="center"><strong>ADB · Fastboot · Recovery · Sideload</strong><br>Use one Android phone to manage another over USB OTG.</p>

<p align="center">
  <a href="https://github.com/Ncorror/NekoFlash-2.0/releases/download/v6.0.0-beta2/NekoFlash-6.0.0-beta2.apk"><img src="docs/assets/readme/download-en.svg" width="196" height="46" alt="Download APK"></a>
  <a href="https://github.com/Ncorror/NekoFlash-2.0/releases/download/v6.0.0-beta2/NekoFlash-6.0.0-beta2.apk.sha256"><img src="docs/assets/readme/checksum-en.svg" width="142" height="46" alt="SHA-256"></a>
  <a href="https://github.com/Ncorror/NekoFlash-2.0/releases"><img src="docs/assets/readme/releases-en.svg" width="162" height="46" alt="All releases"></a>
</p>
<p align="center">
  <a href="https://ncorror.github.io/NekoFlash-2.0/"><img src="docs/assets/readme/website-en.svg" width="150" height="46" alt="Website"></a>
  <a href="https://t.me/+NR_FiUmvXlViOTUy"><img src="docs/assets/readme/telegram-en.svg" width="154" height="46" alt="Telegram"></a>
  <a href="https://ncorror.github.io/NekoFlash-2.0/guides/"><img src="docs/assets/readme/guides-en.svg" width="142" height="46" alt="Guides"></a>
</p>

<p align="center">Android 8.0+ · USB Host / OTG · No root required on the host<br><strong>English</strong> · <a href="README_ru.md">Русский</a></p>

**Current signed release:** [6.0.0-beta2](https://github.com/Ncorror/NekoFlash-2.0/releases/tag/v6.0.0-beta2) · versionCode **240** · [APK](https://github.com/Ncorror/NekoFlash-2.0/releases/download/v6.0.0-beta2/NekoFlash-6.0.0-beta2.apk)

NekoFlash turns an Android phone or tablet into an ADB and Fastboot host. Flash compatible images, send Recovery ZIPs, install APKs, transfer files and run commands directly from your phone. The application keeps complete operation logs and supports the Xiaomi account and bootloader-unlock workflow.

## Connect in three steps

1. **Install the APK on the host phone.** Use the orange download button above and grant installation from your browser or file manager when Android asks.
2. **Connect the target over USB OTG.** Use a data-capable cable or adapter and allow NekoFlash to access the USB device.
3. **Choose the target mode.** For ADB, enable USB debugging and accept its RSA prompt. For Fastboot, boot the target into the bootloader. For Sideload, start ADB Sideload in the target's Recovery.

[Connection help](https://ncorror.github.io/NekoFlash-2.0/help/#start) · [Choose a flashing workflow](https://ncorror.github.io/NekoFlash-2.0/guides/flash-android-without-pc/)

## What you can do

| Tool | Available operations |
| --- | --- |
| **ADB** | Shell, stdout capture to a file on the host phone (`>` and `>>`), APK installation, Push/Pull and device diagnostics. |
| **Fastboot** | Quick Flash, a Mass Flash image queue, partition information and direct commands. |
| **Recovery / Sideload** | Select or clear a ZIP, then send it with a separate Start action. |
| **Xiaomi** | Mi Account session management and the bootloader-unlock workflow. |
| **File transfers** | Resume large Pull transfers from durable checkpoints and verify the final SHA-256. |
| **Operation Center** | Inspect operation status and export complete diagnostic evidence. |

Host root is not required. Target operations depend on the device mode, bootloader state and partition layout. NekoFlash supports devices without A/B slots; it does not assume every device uses them.

**Xiaomi unlock status:** On 22 November 2026, the signed Alpha15 build successfully unlocked a POCO F5 (`marble`) over USB OTG. Fastboot confirmed `unlocked=yes` on a subsequent connection. [Current unlock guide](https://ncorror.github.io/NekoFlash-2.0/guides/xiaomi-unlock-without-pc/).

## New in beta2

- Fastboot now reads partition sizes consistently in device information and backups.
- Before erasing or formatting, check the exact partition. If the connection or slot changes, NekoFlash stops and requires a fresh confirmation.
- When extracting an OTA payload, NekoFlash verifies the declared SHA-256 hashes for operation data and the final partition independently. Listing a payload reads metadata only.
- Startup recovery reads the operation journal in the background. An older result can no longer hide a new error.

## Key features

Open multiple terminal sessions. In Mass Flash, select several images together and review the suggested partitions and order in the plan. Tools now supports RAW ↔ Sparse conversion and extraction from Super and Payload.

- **ADB over Wi-Fi.** Connect both phones to the same Wi-Fi network. On the other phone (Android 11+), open **Developer options → Wireless debugging → Pair device with pairing code** and keep the code visible. In NekoFlash, tap **Wi-Fi** beside Terminal, enter all six digits and tap **Pair and connect**. If several phones offer pairing, choose the one showing your code. When the code has been accepted but the connection service is missing, tap **Search again**. For the last recognized phone, use **Reconnect**. Discovery stops when the dialog closes or the app goes into the background. An established connection can stay active.
- **Manual connection.** If the network blocks discovery, open **Advanced**. Connect using the address and port from the main Wireless debugging screen. To pair first, choose **Pair with code** and use the separate address, port and six digits from the pairing window. [Android wireless debugging guide](https://developer.android.com/tools/adb#connect-to-a-device-over-wi-fi).
- **Terminal.** Tap the session number to switch sessions. Search inserts a command or path. The gear opens terminal settings for text size and extra keys. Hold the output and drag the handles to copy a selection. Ctrl+C interrupts the running command. The default text size is 10 sp. Local system shell commands show a notice when the preview exceeds 200 lines, 8,192 UTF-16 units per line or 65,536 in total. The exit code is unchanged.
- **Command target.** At the normal prompt, `local id` runs on this phone and `adb shell id` runs on the connected phone. Submit commands separately. Use `sh` or `adb shell` for interactive sessions. Type `exit` before switching devices. If the respective phone has `su`, check access with `local su -c id` or `adb shell su -c id`. Look for `uid=0` in the reply to confirm root.
- **ADB transfers.** Tap the top status bar and choose **Device files**. In Android system mode the browser starts in `/sdcard/Download` on the target. Use **Send to device** to upload files into the current folder. To bring a file back, select it in the list and choose **Save to this phone**. The copy goes to `Download/NekoFlash` on the host. A whole-folder download requires confirmation. Terminal `adb push` and `adb pull` accept multiple sources followed by an existing destination directory. Both interfaces work over USB and Wi-Fi.
- **Mass Flash.** Choose **Multiple images** and assign a partition to each image. Set the queue to **Current / exact**, **A**, **B** or **All slots**. The slot choice uses the target's per-partition layout, and explicit names such as `boot_b` are sent as listed. With Fastboot connected, **Plan** shows resolved targets and repeated writes in queue order. The **Operation Center** distinguishes written, failed and skipped targets. For longer queues, **All steps** opens the full list.
- **Quick Flash.** For **Current / exact**, NekoFlash checks the active slot at execution time for slotted partitions. Explicit target names such as `boot_a` are used as entered.

## See the interface

<p align="center">
  <a href="docs/assets/beta1/en-dark-flash.png"><img src="docs/assets/beta1/en-dark-flash.png" width="176" alt="Choose a partition, slot and image."></a>
  <a href="docs/assets/beta1/en-dark-mass.png"><img src="docs/assets/beta1/en-dark-mass.png" width="176" alt="Review the partition assigned to each image before adding it to the queue."></a>
  <a href="docs/assets/beta1/en-dark-tools.png"><img src="docs/assets/beta1/en-dark-tools.png" width="176" alt="Preview the expanded RAW size and free space before conversion."></a>
  <a href="docs/assets/beta1/en-dark-terminal.png"><img src="docs/assets/beta1/en-dark-terminal.png" width="176" alt="Local shell with an extra row of keys."></a>
</p>

Beta 2 · test build #1061 · Android 14 · English · dark theme. [View all eight screens](https://ncorror.github.io/NekoFlash-2.0/#inside)

## Guides

- [Flash Android without a PC](https://ncorror.github.io/NekoFlash-2.0/guides/flash-android-without-pc/) — choose between a Fastboot image, a Recovery ZIP and custom recovery.
- [ADB from another Android phone](https://ncorror.github.io/NekoFlash-2.0/guides/adb-without-pc/) — connect, authorize, use the terminal, install APKs and transfer files.
- [Fastboot from Android](https://ncorror.github.io/NekoFlash-2.0/guides/fastboot-from-android/) — detect the target and inspect its partitions before an operation.
- [Install Recovery, TWRP or OrangeFox](https://ncorror.github.io/NekoFlash-2.0/guides/flash-recovery-twrp/) — select an image for the exact model and partition layout.
- [Send a ZIP with ADB Sideload](https://ncorror.github.io/NekoFlash-2.0/guides/adb-sideload/) — prepare Recovery and start the transfer explicitly.
- [Xiaomi / Redmi / POCO bootloader unlock](https://ncorror.github.io/NekoFlash-2.0/guides/xiaomi-unlock-without-pc/) — account requirements and the current verification status.

## Release integrity

Download the public signed APK from [GitHub Releases](https://github.com/Ncorror/NekoFlash-2.0/releases/latest). The **SHA-256** button downloads its checksum file directly.

<details>
<summary>APK checksum and release contents</summary>

SHA-256 of `NekoFlash-6.0.0-beta2.apk`:

```text
85e1c5816a6a6c262f7692535187b28428b68dba876d72f4cb94a1fbc2ef390f
```

Download the signed APK, its checksum and the corresponding sources for bundled tools in `filesystem-tools-source.tar.gz` and `terminal-tools-source.tar.gz`.

</details>

<details>
<summary>Validation and known device cases</summary>

[Build #1061 checks](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53162421609) · [Signing and publication](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53162421482)

- **POCO X3 Pro / vayu:** Fastboot format/wipe and subsequent Android boot — FIELD PASS.
- **X3 Pro host → X3 Pro target:** repeated 128 MiB Pull/Push with matching SHA-256 — FIELD PASS.
- **Recovery/Sideload, Mass Flash, ADB/Fastboot transitions and terminal rotation/input:** accepted field evidence on the documented rigs.
- **POCO F7 / onyx as host:** intermittent long inbound USB transfer failures remain documented; resumable Pull preserves completed checkpoints.
- **POCO F5 / marble:** Xiaomi Unlock and Quick Flash to `recovery` — FIELD PASS on Alpha15. The flash log shows `flash:recovery`, and the bootloader returned `Variable Not found` for `has-slot:recovery`. [Field test record](docs/testing/PHYSICAL-TEST-EVIDENCE-LEDGER-2026-11-08-RU.md).

[Current status](docs/STATUS.md) · [Hardware validation](docs/HARDWARE_VALIDATION.md) · [USB troubleshooting](docs/USB_CONNECTION_TROUBLESHOOTING.md)

</details>

## Help, feedback and contributions

Join [Telegram](https://t.me/+NR_FiUmvXlViOTUy) for discussion or [open a GitHub issue](https://github.com/Ncorror/NekoFlash-2.0/issues) with both phone models, Android/firmware versions, the NekoFlash version, reproduction steps and the exact outcome. Include the application's diagnostic ZIP when needed; complete raw logs are retained.

For development and review, start with [the documentation index](docs/README.md) and [the current status](docs/STATUS.md). [Professional recovery policy](docs/PROFESSIONAL_RECOVERY_POLICY.md) · [Security](docs/SECURITY.md) · [Privacy](PRIVACY.md).

Maintained by [Ncorror](https://github.com/Ncorror), with project collaborator [IQ-HARRY7](https://github.com/IQ-HARRY7).

[Apache 2.0](LICENSE) · [Artwork terms](ASSETS_LICENSE.md) · [Third-party notices](THIRD_PARTY_NOTICES.md) · [Changelog](CHANGELOG.md)
