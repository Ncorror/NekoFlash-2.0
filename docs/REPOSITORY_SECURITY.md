# NekoFlash 2.0 — repository and release security

## Current workflows and release

- [Build Android APK](../.github/workflows/build.yml) runs on pushes to `main`, pull requests targeting `main`, and manual dispatch. A manual dispatch with `sign_release` on `main` can produce a signed Actions artifact in `nekoflash-release`.
- [Publish NekoFlash Release](../.github/workflows/release.yml) runs on a `v*` tag push or a `main` push that changes `.github/RELEASE_REQUEST`. The release-request path creates the version tag after exact-SHA main CI passes. The workflow verifies the same CI result before signing and publication.
- [Beta 2](https://github.com/Ncorror/NekoFlash-2.0/releases/tag/v6.0.0-beta2) ships the signed APK, SHA-256 file and both source archives. See [release evidence](STATUS.md).
- Preserve main, the Pages publishing branch and release tags. Check ancestry and open PRs before deleting merged work. Branch protection and approval settings must be verified separately in GitHub.

## Experimental preview workflow

- [Experimental Android CI](../.github/workflows/experimental.yml) runs only on pushes to the exact experimental branch. Its debug/test steps are projected from the existing build workflow and checked by `tests/check_experimental_ci.py`.
- Only read contents permission, no environment, no signing secrets or release/tag/Pages jobs; checkout does not persist credentials. The preview app and instrumentation identity are explicitly checked and the APK-only kit has a separate artifact name.
- The installed preview package has a separate private Android sandbox, but the inherited external Download/NekoFlash workspace is still shared by design. Use fresh emulators for preview CI; do not claim physical side-by-side file isolation until workspace handling is tested and agreed.
- The branch is public and independent history is not access control. Verify an active rule blocking deletion and non-fast-forward updates for its exact ref. Neither the root-commit isolation nor successful CI proves administrative protection. Do not test protections using destructive pushes or deletion.
- The main cleanup script must not compare unrelated experimental heads as though they shared main ancestry. Protect the experimental branch before future main release/cleanup; any main-side fix is a separate maintenance decision.

## Source-enforced release gates

The workflow requires:
- exact `versionName` ↔ `v$versionName`;
- release tag commit == current `main`;
- exact-SHA successful main CI before tag/signing;
- protected `nekoflash-release` environment before signing secrets;
- permanent certificate SHA-256 `3d9d8ec98ff5a0aa5e72a257f02babe19c0ff91f0af431955aa9afe8901cf5b2`;
- APK certificate re-verification after build;
- APK/filesystem verification before GitHub Release publication.

## Remaining manual GitHub Settings hardening

The source repository cannot create administrative rulesets through the connected GitHub App. The owner should configure this in **Settings → Rules → Rulesets**.

For `main`:
- require a Pull Request before merge;
- require the real CI checks selected from a successful main run;
- block force pushes;
- restrict branch deletion;
- require conversation resolution if desired.

For a solo maintainer, do not require an approval that the author is technically unable to provide unless a second trusted reviewer is available.

For `v*` tags:
- restrict updates and deletion;
- if tag creation is restricted too, explicitly allow the trusted release workflow/admin path so the automated exact-main release flow is not broken.

After enabling rulesets, perform a non-destructive verification with an ordinary PR. Do **not** create a fake production `v*` tag just to test the rule; the tag path is a real publish path.

## Secrets

Signing secrets belong only in `nekoflash-release`, not in ordinary CI. Never commit a JKS, Base64 keystore or passwords.
