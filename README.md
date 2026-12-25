# OmegA Messenger (Android)

OmegA Messenger is an unofficial Android Messenger client. Its authoritative source repository is this repository, and all Android development takes place on the `main` branch.

- **Android application ID:** `com.omega.messenger`
- **Authoritative source repository:** [OmegA-messenger-source](https://github.com/octopusworldpro-web/OmegA-messenger-source)
- **Required working branch:** `main`
- **Android project:** [`android/`](android/)
- **Current published Stable:** `0.1.8` ([release](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/v0.1.8)).
- **Latest published Beta:** `0.1.7-beta.222` ([release](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/beta-0.1.7-beta.222)).
- **Next Beta sequence:** `0.1.9-beta.N`, where N is the Android APK workflow run number.
- **Next Stable target:** `0.1.9` (configured in the Stable selector; not yet published).
- **Beta build policy:** normal `main` pushes build an APK and upload a 14-day Actions artifact only. They do not publish a public APK or update `latest-beta.json`. A manual `android-apk.yml` dispatch publishes Beta only when `publish=true` is explicitly selected.
- **Stable publishing:** an explicitly approved `[stable-release]` commit on `main` selects Stable `0.1.9` in the shared Android workflow. The separate [`android-release.yml`](.github/workflows/android-release.yml) remains a manual/tag fallback.
- **Release downloads and manifests:** [OmegA Messenger Releases](https://github.com/nirzon-islam/OmegA-Messenger-Releases)

This repository is the sole source of truth for OmegA Messenger Android work. Do not use `OmegA-FCA-test` or its `messenger` branch for Android changes. The repository root also contains Node.js FCA package material used by the embedded integration; do not confuse that package with the Android app itself.

## Project layout

- `android/app/src/main/java/com/omega/messenger/` — Android application code.
- `android/app/src/main/assets/node/` — bundled Node.js runtime assets used by the app.
- `android/app/src/main/cpp/` — native Android/Node bridge.
- `android/app/build.gradle.kts` — Android application and version configuration.
- `android/WHATS-NEW-BETA.md` — cumulative Beta changes waiting to be included in the next Stable release.

## Build

Open the `android/` directory as the Gradle project in Android Studio and build the `app` module. This repository currently does not include a Gradle wrapper, so do not use an assumed `./gradlew` command.

The app's configured Android minimum SDK is 30. Release builds require the configured signing credentials and the release workflow's version inputs. Do not infer a release from a local build alone.

## Release channels and What's New policy

Stable and Beta are separate release channels with separate manifests in the release repository. The next Beta line is `0.1.7-beta.N`; N is the Android APK workflow run number in this repository. The same workflow selects Stable `0.1.9` only when a `push` event's HEAD commit message contains the exact marker `[stable-release]`. Normal pushes and manual dispatches build Beta `0.1.9-beta.N`; public Beta publication requires the manual dispatch input `publish=true`.

Every Beta update must add its user-visible changes to [the cumulative Beta What's New log](android/WHATS-NEW-BETA.md). Keep the entries in chronological order and retain them across Beta releases. When preparing a Stable release, carry all still-pending entries since the previous Stable baseline into that Stable release's What's New notes. Only reset the pending section after the new Stable release and its manifest have been verified.

## Safety and account control

The app is intended for user-controlled, human-initiated use. Do not add unsolicited messaging, automatic replies, or autonomous outbound interactions. Do not implement techniques to evade Facebook's automated-behavior detection or disguise automation as human activity. Facebook checkpoints and security challenges must remain user-resolved stop conditions.

Keep session data and credentials private. Never commit AppState files, cookies, passwords, 2FA seeds, API keys, or populated secret configuration files. A successful build or CI run does not prove that Facebook will accept a session or private API operation.

## Validation and releases

Verify the exact commit's Android CI result before describing a build as successful. Verify the release artifact, tag, channel manifest, version, and release notes before describing a release as published. A Stable release must not overwrite the Beta manifest, and a Beta release must not overwrite the Stable manifest. Follow [`RELEASE-PROCESS.md`](RELEASE-PROCESS.md) exactly; do not substitute a Beta build for Stable or assume that an ordinary commit publishes Stable.
