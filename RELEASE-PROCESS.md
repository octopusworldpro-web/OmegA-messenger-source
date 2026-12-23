# OmegA Messenger Android release process

This is the authoritative release procedure for `OmegA-messenger-source`. Work only on `main`.

## Beta release

- Normal app/runtime source commits on `main` trigger `.github/workflows/android-apk.yml`.
- A manual run of that workflow also builds Beta.
- The workflow assigns `0.1.7-beta.N`, where `N` is the GitHub Actions run number.
- It publishes `beta-0.1.7-beta.N`, uploads `omega-messenger-beta.apk`, and updates only `latest-beta.json`.
- Beta runs require `BETA_ACCESS_PASSWORD` in addition to the signing and release credentials.

## Stable release — normal commit-based method

1. Confirm the intended Stable source and its checks on `main`.
2. Make the Stable release commit on `main` with **`[stable-release]` in that commit's message**. Example:

   `[stable-release] Release OmegA Messenger v0.1.7`

3. Ensure that commit changes at least one path watched by `.github/workflows/android-apk.yml` (Android source/config, FCA source/build files, scripts, or the workflow itself). The workflow uses path filters, so a documentation-only commit will not start the APK build.
4. The push automatically starts the existing Android APK workflow. On a push event, the exact marker selects `assembleRelease`, version `0.1.7`, and the Stable output directory. Without the marker, the same workflow remains Beta-only.
5. The Stable path does not require `BETA_ACCESS_PASSWORD`. It requires `ANDROID_KEYSTORE_BASE64`, `ANDROID_SIGNING_PASSWORD`, and `RELEASES_REPO_TOKEN`.
6. The workflow verifies package ID, version, signature, alignment, APK integrity and `arm64-v8a`; then publishes the non-prerelease tag `v0.1.7`, uploads `omega-messenger-stable.apk`, and updates only `latest-stable.json`.
7. Confirm the successful run, Stable release asset, non-prerelease status, and manifest before calling the release published.

**Important:** The commit message marker must be on the pushed HEAD commit. A normal commit, a Beta workflow dispatch, or a Beta tag does not publish Stable. Do not label a `0.1.7-beta.N` APK as Stable.

## Manual fallback

`.github/workflows/android-release.yml` remains available for an explicitly dispatched Stable version or a pushed `vX.Y.Z` tag. Use it only as a fallback; the routine project workflow is the commit-marker method above. It uses the same three Stable credentials and publishes to the same Stable release channel.

## Release notes and manifests

- Keep pending user-visible Beta changes in `android/WHATS-NEW-BETA.md`.
- Prepare the Stable summary in `android/WHATS-NEW-STABLE.md`.
- The Stable release workflow prepends the machine-readable `OOMEGA_VERSION_CODE` line to the Stable notes so the release manifest can derive the version code.
- Never update `latest-stable.json` from a Beta release or `latest-beta.json` from a Stable release.
- Do not configure `NPM_TOKEN`; it is not required for Android releases.
