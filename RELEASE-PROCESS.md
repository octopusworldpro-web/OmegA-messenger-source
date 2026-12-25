# OmegA Messenger Android release process

This is the mandatory release runbook for `OmegA-messenger-source`. Read it before every release-related edit, workflow dispatch, tag, or publish action. Work only on `main`.

## Hard stop: APK publication permission

- A successful run of `.github/workflows/android-apk.yml` does not mean "build only": it publishes a channel APK to the public Releases repository and updates that channel's manifest.
- A successful run of `.github/workflows/android-release.yml` also publishes a Stable APK and updates `latest-stable.json`.
- **Never dispatch a publishing workflow, push a release-triggering commit/tag, or publish an APK unless the user explicitly asks to publish/release that channel.**
- If the user asks only to prepare or update this guide, inspect code, or make a non-release change, do not trigger a publishing workflow. A root-only edit to this file is outside the Android workflow's watched paths and must not publish an APK.
- If the user asks for a build but says not to publish, stop: the current workflows combine build and publication. Do not run them as a build-only shortcut. Explain that a separate build-only workflow/mode would need explicit approval and implementation.
- Before taking action, identify the requested channel (Beta or Stable). If it is not explicit, ask one concise clarification. Never infer Stable from a version number or from a successful Beta run.

## Beta release — default path

- A normal push to `main` that changes a watched app/runtime path triggers `.github/workflows/android-apk.yml`.
- A manual dispatch of `android-apk.yml` is also **Beta**, not Stable.
- Unless the Stable marker rule below matches, the workflow selects:
  - Version name: `0.1.7-beta.<GitHub Actions run number>` (for example, run #222 produces `0.1.7-beta.222`).
  - Gradle task: `assembleDebug`.
  - Public prerelease tag: `beta-0.1.7-beta.<run number>`.
  - APK asset: `omega-messenger-beta.apk`.
  - Manifest: `latest-beta.json` only.
- Beta requires `BETA_ACCESS_PASSWORD`, `ANDROID_KEYSTORE_BASE64`, `ANDROID_SIGNING_PASSWORD`, and `RELEASES_REPO_TOKEN`.
- Do not describe a Beta run as Stable. Confirm its channel, tag, APK asset, prerelease flag, and Beta manifest independently.

## Stable release — normal commit-marker path

1. Confirm the user explicitly authorized a Stable publication.
2. Read the current Stable version selector in `.github/workflows/android-apk.yml` and the current Stable notes in `android/WHATS-NEW-STABLE.md`. Do not assume the version written in this guide is still current.
3. Confirm intended Stable source changes and checks on `main`.
4. Prepare/update `android/WHATS-NEW-STABLE.md` for the intended release.
5. Create the Stable release commit on `main` with the exact marker `[stable-release]` in the **HEAD commit message**, e.g. `[stable-release] Release OmegA Messenger vX.Y.Z`.
6. The commit must change at least one path watched by `.github/workflows/android-apk.yml`: `android/**`, `src/**`, `package.json`, `package-lock.json`, `scripts/**`, or the workflow files listed in its path filter. A root-only documentation commit does not trigger this workflow.
7. The push starts `android-apk.yml`. Its selector checks both `GITHUB_EVENT_NAME=push` and the HEAD commit message marker. With the marker it selects `assembleRelease`, the Stable version configured in that workflow, and the Stable output directory. Without the marker it is Beta.
8. Stable requires `ANDROID_KEYSTORE_BASE64`, `ANDROID_SIGNING_PASSWORD`, and `RELEASES_REPO_TOKEN`; it does not require `BETA_ACCESS_PASSWORD`.
9. The Stable path publishes non-prerelease tag `vX.Y.Z`, asset `omega-messenger-stable.apk`, and updates `latest-stable.json` only.
10. Verify the exact run's selected channel, successful build/verification steps, non-prerelease release tag, Stable APK asset, and Stable manifest before reporting publication complete.

**Critical:** The marker must be in the pushed HEAD commit. A normal push, manual dispatch of `android-apk.yml`, or Beta tag is not a Stable release. Never call a Beta artifact Stable.

## Separate Stable fallback workflow

- `.github/workflows/android-release.yml` is a separate fallback. It publishes Stable when manually dispatched with a semantic version or when a `vX.Y.Z` tag is pushed.
- Use it only when the user explicitly requests Stable publication and the normal marker-based route is unsuitable.
- It requires the same three Stable credentials and publishes `omega-messenger-stable.apk` plus `latest-stable.json`.
- A tag push to this workflow is a publishing action. Never create/push a `v*` tag as a test.

## Run-number and version terminology

- A GitHub Actions run number (e.g. `#222`) is an execution sequence number, not an app version or release tag.
- In the current Beta selector, run #222 maps to app version `0.1.7-beta.222`; that run is still Beta.
- Stable app version is the semantic version configured in the Stable selector, currently `0.1.9` at the time this guide was updated. Re-check the workflow before every release.
- Never bump a version merely to make a workflow run. Do not claim a version is published until the release and manifest are verified.

## Notes, manifests, and secrets

- Beta notes: `android/WHATS-NEW-BETA.md`.
- Stable notes: `android/WHATS-NEW-STABLE.md`.
- Never update `latest-stable.json` from a Beta run or `latest-beta.json` from a Stable run.
- The Stable path prepends machine-readable `OOMEGA_VERSION_CODE` and APK SHA-256 values to its release notes for manifest generation.
- Do not configure `NPM_TOKEN`; it is not required for Android releases.

## Required preflight checklist

- [ ] Read this runbook and inspect the live workflow selector/triggers.
- [ ] Confirm the user explicitly authorized APK publication.
- [ ] Confirm the requested channel: Beta or Stable.
- [ ] Confirm the intended version and release notes.
- [ ] Confirm the correct workflow/trigger for that channel.
- [ ] After the run, verify the release tag, APK asset, prerelease status, and matching manifest.
- [ ] Report the run number separately from the app version.
