# NekoFlash 2.0 documentation

This directory intentionally separates **current operational documentation** from historical evidence.

## Current sources of truth

- [ARCHITECTURE.md](ARCHITECTURE.md) — experimental baseline, component boundaries and function-parity gates.
- [STATUS.md](STATUS.md) — signed release, development changes, and automated validation for the exact source snapshots.
- [HARDWARE_VALIDATION.md](HARDWARE_VALIDATION.md) — hardware results by build, device, and operation, with links to the physical evidence ledgers.
- [USB_CONNECTION_TROUBLESHOOTING.md](USB_CONNECTION_TROUBLESHOOTING.md) — current USB/OTG troubleshooting.
- [SECURITY.md](SECURITY.md) — application security/privacy model.
- [REPOSITORY_SECURITY.md](REPOSITORY_SECURITY.md) — CI, signing and GitHub administration state.
- [LEGAL_REVIEW.md](LEGAL_REVIEW.md) — licensing/distribution checklist.
- [PROFESSIONAL_RECOVERY_POLICY.md](PROFESSIONAL_RECOVERY_POLICY.md) — raw diagnostic and expert-operation policy.
- [../PRIVACY.md](../PRIVACY.md) and [../THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md).

## Historical evidence

- [Hardware validation](HARDWARE_VALIDATION.md) links to the original device records and test ledgers.
- [Archived documentation](https://github.com/Ncorror/NekoFlash-2.0/tree/f299833a70f75da2b29d2a27afe06b1899b011ed/docs) preserves the Alpha11 audit, earlier UI designs, terminal prototype, screenshots and development timeline.

## Public site

[English](https://ncorror.github.io/NekoFlash-2.0/) · [Русский](https://ncorror.github.io/NekoFlash-2.0/ru/) · [Sitemap](https://ncorror.github.io/NekoFlash-2.0/sitemap.xml)

The [website workflow](../.github/workflows/pages.yml) runs after public site edits reach `main`, after a successful signed release workflow, or manually on `main`. Keep the Pages source set to the root of `gh-pages`. The branch is also a fallback if a build fails. Never upload all of `docs/`. It contains project notes, test evidence and the legacy host's verification file.

Edit the root-relative HTML templates, assets and sitemap here. The [builder](../scripts/build_pages.py) converts root paths to the project prefix. To check a local build, run `python3 scripts/build_pages.py` from the repository root. Add `--output /path/to/new-directory` to export. For a live-release build, pass `--release` followed by the JSON from `gh api repos/Ncorror/NekoFlash-2.0/releases/latest`. The workflow checks the APK digest, checksum file and signing certificate before pushing. Debug artifacts and historical test labels are independent of public downloads.

### Updating interface screenshots

Use the API 34 evidence archive from the same application revision. Verify its SHA-256, then copy only the eight `android-interface-ui/en-dark-*.png` files to `docs/assets/beta1/`. The directory name is retained for existing links. Current images are from beta2 CI #1061. The instrumentation test checks language and night mode before capture. The Russian test matrix remains independent. Review the terminal, dialogs and banner for system overlays before publication. Update both README galleries, the localized captions and social preview together. Run `python3 tests/check_pages.py` and `python3 tests/check_docs.py`.

### Search indexing

For Google Search Console use the URL-prefix property `https://ncorror.github.io/NekoFlash-2.0/`. If Google requests an HTML file, use the exact one issued for that property at the root of `gh-pages`. Keep it after verification. Submit `sitemap.xml` in the same property. Ownership and indexing counts from the previous host do not transfer.

[4PDA_POST_RU.bbcode](4PDA_POST_RU.bbcode) is the copyable forum draft. Updating this file does not publish a post.
