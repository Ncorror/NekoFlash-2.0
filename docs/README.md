# NekoFlash 2.0 documentation

This directory intentionally separates **current operational documentation** from historical evidence.

## Current sources of truth

- [STATUS.md](STATUS.md) — signed release, development changes, and automated validation for the exact source snapshots.
- [HARDWARE_VALIDATION.md](HARDWARE_VALIDATION.md) — hardware results by build, device, and operation, with links to the physical evidence ledgers.
- [USB_CONNECTION_TROUBLESHOOTING.md](USB_CONNECTION_TROUBLESHOOTING.md) — current USB/OTG troubleshooting.
- [SECURITY.md](SECURITY.md) — application security/privacy model.
- [REPOSITORY_SECURITY.md](REPOSITORY_SECURITY.md) — CI, signing and GitHub administration state.
- [LEGAL_REVIEW.md](LEGAL_REVIEW.md) — licensing/distribution checklist.
- [PROFESSIONAL_RECOVERY_POLICY.md](PROFESSIONAL_RECOVERY_POLICY.md) — raw diagnostic and expert-operation policy.
- [../PRIVACY.md](../PRIVACY.md) and [../THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md).

## Historical evidence

- [AUDIT_2026-11-13.md](AUDIT_2026-11-13.md) — repository audit at the Alpha11 release, including GitHub settings observed on 13 November.
- [evidence/](evidence/) contains older device-specific release evidence.
- [design-approved/](design-approved/) contains historical approved mockups/decisions. They are not current implementation instructions.

Old REV/refactor/source-audit snapshots were removed from the active tree after the alpha11 release. They remain available through Git history when forensic comparison is actually needed.

## Public site

[English](https://ncorror.github.io/NekoFlash-2.0/) · [Русский](https://ncorror.github.io/NekoFlash-2.0/ru/) · [Sitemap](https://ncorror.github.io/NekoFlash-2.0/sitemap.xml)

The [website workflow](../.github/workflows/pages.yml) runs after public site edits reach `main`, after a successful signed release workflow, or manually on `main`. Keep the Pages source set to the root of `gh-pages`. The branch is also a fallback if a build fails. Never upload all of `docs/`. It contains project notes, test evidence and the legacy host's verification file.

Edit the root-relative HTML templates, assets and sitemap here. The [builder](../scripts/build_pages.py) converts the original host and root paths to the project prefix. To check a local build, run `python3 scripts/build_pages.py` from the repository root. Add `--output /path/to/new-directory` to export. For a live-release build, pass `--release` followed by the JSON from `gh api repos/Ncorror/NekoFlash-2.0/releases/latest`. The workflow checks the APK digest, checksum file and signing certificate before pushing. Debug artifacts and historical test labels are independent of public downloads.

For Google Search Console use the URL-prefix property `https://ncorror.github.io/NekoFlash-2.0/`. If Google requests an HTML file, use the exact one issued for that property at the root of `gh-pages`. Keep it after verification. Submit `sitemap.xml` in the same property. Ownership and indexing counts from the previous host do not transfer.

[4PDA_POST_RU.bbcode](4PDA_POST_RU.bbcode) is the copyable forum draft. Updating this file does not publish a post.
