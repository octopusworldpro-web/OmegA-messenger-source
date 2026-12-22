# OmegA Messenger (Android)

OmegA Messenger is an unofficial Android Messenger client developed from the OmegA FCA codebase. The Android application lives in the `android/` directory of this repository; this branch is the Android app's source branch.

- **Android application ID:** `com.omega.messenger`
- **Source repository:** [OmegA-FCA-test](https://github.com/octopusworldpro-web/OmegA-FCA-test)
- **Android source branch:** `messenger`
- **Android project:** [`android/`](android/)
- **Current Stable baseline:** `0.1.4`
- **Next planned Beta:** `0.1.5-beta.448` (planned; not a release claim)
- **Release downloads and manifests:** [OmegA Messenger Releases](https://github.com/nirzon-islam/OmegA-Messenger-Releases)

The repository originated as an FCA project. The `messenger` branch contains the Android Messenger application built from that codebase, including its Android UI, native bridge, and bundled Node.js runtime assets. For Android app work, use the `android/` project—not the root Node.js package documentation or its historical branch references.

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

Stable and Beta are separate release channels with separate manifests in the release repository. Beta versions advance from the latest Stable version according to the project's versioning rule; do not derive a Beta version by incrementing the current Stable version's patch number without the Beta sequence.

Every Beta update must add its user-visible changes to [the cumulative Beta What's New log](android/WHATS-NEW-BETA.md). Keep the entries in chronological order and retain them across Beta releases. When preparing a Stable release, carry all still-pending entries since the previous Stable baseline into that Stable release's What's New notes. Only reset the pending section after the new Stable release and its manifest have been verified.

## Safety and account control

The app is intended for user-controlled, human-initiated use. Do not add unsolicited messaging, automatic replies, or autonomous outbound interactions. Do not implement techniques to evade Facebook's automated-behavior detection or disguise automation as human activity. Facebook checkpoints and security challenges must remain user-resolved stop conditions.

Keep session data and credentials private. Never commit AppState files, cookies, passwords, 2FA seeds, API keys, or populated secret configuration files. A successful build or CI run does not prove that Facebook will accept a session or private API operation.

## Validation and releases

Verify the exact commit's Android CI result before describing a build as successful. Verify the release artifact, tag, channel manifest, version, and release notes before describing a release as published. A Stable release must not overwrite the Beta manifest, and a Beta release must not overwrite the Stable manifest.
