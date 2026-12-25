# OmegA Messenger Android release process

Mandatory runbook for `octopusworldpro-web/OmegA-messenger-source`. Work only on `main`. Read this file and inspect the live workflow before every release-related edit, dispatch, tag, or publication.

## What the in-app Check Update can see

- The in-app updater does **not** read GitHub Actions artifacts. An APK shown under Actions is a temporary build artifact for testing/download; it does not make an update available to app users.
- Check Update is driven by the public channel manifest in `nirzon-islam/OmegA-Messenger-Releases`: Beta clients use `latest-beta.json`; Stable clients use `latest-stable.json`.
- A channel update is available only after its APK has been published as the correctly named asset in a public GitHub Release **and** that channel's manifest has been updated with the matching version, download URL, versionCode, and publication timestamp.
- Therefore, never tell users that a build-only run has delivered an in-app update. Report it as an Actions artifact only. After publication, verify both the release asset and matching manifest before saying Check Update can see it.
- Required order for the current release line: publish and verify Stable `v0.1.9` first; only then may a separately authorized Beta dispatch use `publish=true` and publish `latest-beta.json`. A Stable release does not itself publish a Beta update.

## Publication gate

- A normal push to `main` builds Beta and uploads a 14-day GitHub Actions artifact. It does **not** publish a public APK, create a Beta release tag, or update `latest-beta.json`.
- A manual dispatch of `.github/workflows/android-apk.yml` also builds Beta by default. The `publish` input defaults to `false`; select `true` only after the user explicitly authorizes a public Beta release **and** the configured Stable version has been fully published and verified.
- **Stable-before-Beta lock:** Beta publication is blocked until the configured Stable release exists as a non-draft, non-prerelease GitHub Release with `omega-messenger-stable.apk`, and `latest-stable.json` matches that exact Stable version/tag with a valid APK URL and publication timestamp. A Stable build/artifact alone does not unlock Beta. Build-only Beta remains available while locked.
- When the next Stable target changes, update the single `STABLE_VERSION` value in `.github/workflows/android-apk.yml` and this runbook together. Never weaken or bypass the gate to publish Beta early.
- A Stable commit containing `[stable-release]` in the pushed HEAD commit message selects Stable and publishes it. Never create that marker commit without explicit user authorization to publish Stable.
- `.github/workflows/android-release.yml` is a Stable publishing fallback. A manual dispatch or `vX.Y.Z` tag push publishes; never use it as a test.
- **Never publish an APK or change a public release/manifest unless the user explicitly asks to publish that channel.** A request to inspect, optimize, bump a version, or build is not by itself permission to publish.
- If the user requests a build but says not to publish, use the normal push build-only path. Do not manually dispatch with `publish=true`.

## Beta

- Current Beta version line: `0.1.9-beta.N`, where `N` is the GitHub Actions run number.
- Example: a future run #N produces app version `0.1.9-beta.N`; the run number is not itself the app version.
- Normal watched-path pushes to `main` run `assembleDebug`, verify the APK, and upload an Actions artifact named `omega-messenger-beta-0.1.9-beta.N` (14-day retention). No public release or manifest is changed.
- To publish Beta after explicit approval **and after the configured Stable version is fully published**, manually dispatch `android-apk.yml` with `publish=true`. The workflow independently verifies the matching Stable release tag, non-prerelease status, stable APK asset, and `latest-stable.json` before allowing Beta publication. Until then, `publish=true` fails closed; build-only Beta still works.
- Once unlocked, the workflow publishes prerelease tag `beta-0.1.9-beta.N`, asset `omega-messenger-beta.apk`, and updates `latest-beta.json` only.
- Beta builds require `BETA_ACCESS_PASSWORD`, `ANDROID_KEYSTORE_BASE64`, `ANDROID_SIGNING_PASSWORD`, and `RELEASES_REPO_TOKEN`.
- Never describe an Actions artifact as a published Beta release.

## Stable

- Latest published Stable: `v0.1.8`.
- Next configured Stable target: `0.1.9` (not published until verified).
- This configured Stable target is also the Beta-publication unlock requirement. Beta `publish=true` remains blocked until `v0.1.9` and its stable APK/manifest are verified.
- Confirm explicit Stable-publication authorization. Inspect `.github/workflows/android-apk.yml`'s current Stable selector and `android/WHATS-NEW-STABLE.md`; never assume this guide's version is current.
- Prepare Stable notes, then create a commit on `main` with the exact marker `[stable-release]` in the pushed HEAD commit message, e.g. `[stable-release] Release OmegA Messenger v0.1.9`.
- The commit must change a path watched by `android-apk.yml`: `android/**`, `src/**`, `package.json`, `package-lock.json`, `scripts/**`, or a workflow path in the filter. A root-only documentation commit does not trigger it.
- The push selects `assembleRelease`, the Stable version configured in the workflow, and the Stable output directory. Without the exact marker on a push event, it remains Beta build-only.
- Stable requires `ANDROID_KEYSTORE_BASE64`, `ANDROID_SIGNING_PASSWORD`, and `RELEASES_REPO_TOKEN`; it does not require `BETA_ACCESS_PASSWORD`.
- Verify the exact run, package/version/signature/alignment/ABI checks, non-prerelease tag `vX.Y.Z`, asset `omega-messenger-stable.apk`, and `latest-stable.json` before reporting Stable published.

## Separate Stable fallback

- `.github/workflows/android-release.yml` publishes Stable when manually dispatched with a semantic version or when a `vX.Y.Z` tag is pushed.
- Use it only for an explicitly authorized Stable release when the normal marker route is unsuitable.
- It requires the three Stable credentials above and publishes `omega-messenger-stable.apk` plus `latest-stable.json`.

## Version and run-number terminology

- Latest published Stable: `0.1.8`; next configured Stable target: `0.1.9`.
- Latest published Beta before the next performance build: `0.1.7-beta.222`.
- Historical run #222 published app version `0.1.7-beta.222`; #222 was the Actions run number, not a version number by itself.
- New Beta builds use `0.1.9-beta.N` to follow the next Stable target. Re-check the live selector before each build.
- Do not bump a version merely to generate a run. Do not claim a version is published until the release tag, asset, and matching manifest are verified.

## Notes, manifests, and secrets

- Beta notes: `android/WHATS-NEW-BETA.md`; Stable notes: `android/WHATS-NEW-STABLE.md`.
- Keep Beta and Stable manifests separate: Beta writes only `latest-beta.json`; Stable writes only `latest-stable.json`.
- Stable release notes include machine-readable `OOMEGA_VERSION_CODE` and APK SHA-256 values for manifest generation.
- Do not configure `NPM_TOKEN`; Android releases do not use it.
- Never print or commit credentials, cookies, AppState, keystores, signing passwords, or populated secret files.

## Required preflight

- [ ] Read this runbook and inspect live workflow triggers, inputs, selectors, and release conditions.
- [ ] Confirm the user explicitly authorized public APK publication if publishing is requested.
- [ ] Confirm Beta vs Stable and the intended version.
- [ ] Confirm release notes and the watched path/trigger.
- [ ] After the run, verify build checks and the correct artifact/release/manifest.
- [ ] Report GitHub Actions run number separately from app version.
