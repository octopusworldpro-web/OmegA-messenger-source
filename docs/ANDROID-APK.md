# OmegA Messenger — Android APK Project

## Current verified release and CI status — 2026-12-25

- Latest published Stable: [v0.1.8](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/v0.1.8); signed Stable APK and `latest-stable.json` are published.
- Latest published Beta: [0.1.7-beta.222](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/beta-0.1.7-beta.222); this is the historical Beta line.
- Next configured Stable target: `0.1.9`; next Beta line: `0.1.9-beta.N`, where N is the Android workflow run number.
- Normal pushes to `main` build and verify a Beta APK, then upload a 14-day GitHub Actions artifact only. Public Beta publication requires a manual `android-apk.yml` dispatch with `publish=true`. Stable publication requires the explicitly authorized `[stable-release]` HEAD-commit marker.
- Reference Messenger APK inspected from the repository's decompiled source: version `591.1.0.72.94`, ARM64. Its decompiled tree includes an ART Baseline Profile and Facebook's Drawee image-view components.
- Performance audit and current fixes: avoid inbox fetches while a conversation is open; skip redundant full-history fetches after locally applied reactions; throttle repeated participant profile lookups; isolate inbox/paging/E2EE cache I/O from active message work; and persist reaction/unsend snapshots off the UI thread. The inbox UI still uses a non-virtualized ScrollView and remains a candidate for a separate measured UI-list refactor.
- No Android unit/instrumentation test suite is currently configured. GitHub Actions verifies compilation and packaging, not live Facebook login, E2EE interoperability, notification delivery, or UI smoothness on a physical device.
- `MediaCache` remains an app-private image cache. `MANAGE_EXTERNAL_STORAGE` is actively referenced by the All Files Access settings flow; do not remove it without auditing that feature.

> **Repository lock:** The only authoritative Android source is `octopusworldpro-web/OmegA-messenger-source`, branch `main`. All Android code, tests, workflows, releases and documentation work must use this repository and branch. `OmegA-FCA-test` and its `messenger` branch are not valid Android work targets.


## Project goal

Build a standalone Android application named **OmegA Messenger** that provides a Messenger-style interface and uses the FCA implementation in this repository as its messaging integration layer.

The Android app must be independently installable as an APK. A GoatBot runtime is not a required part of the mobile app.

## Source and branch policy

- **Authoritative Android app repository:** https://github.com/octopusworldpro-web/OmegA-messenger-source
- Repository: `octopusworldpro-web/OmegA-messenger-source`
- Required working branch: `main` (only)
- Android application source lives under `android/` in this repository. The repository root also contains the embedded FCA Node.js package; it is part of this same source repository, not a reason to switch repositories.
- Before every task, verify the Git remote/repository and current branch. If they are not this repository and `main`, stop and switch to the authoritative source before making changes.
- Do not use `OmegA-FCA-test`, its `messenger` branch, or any other repository as the Android source.
- Commit all Android app changes to `main`; do not create a parallel Android working branch unless the user explicitly requests it.
- Preserve existing FCA behavior and source files. Do not remove or rewrite FCA implementation files as part of Android documentation work.
- Verify the repository tree and current implementation before changing or deleting existing documentation.

## Product scope

### Core application
- Native Android application with a Messenger-inspired chat-list and conversation UI.
- Manual, user-initiated Facebook authentication using a supported and secure login/session flow.
- Persistent session handling with secure local storage; never store plaintext passwords.
- Account identity and session validation feedback.
- Conversation list, message history, and individual conversation screen.

### Messaging and connectivity
- Integrate the repository's FCA login, session, MQTT/realtime, and message APIs where they are verified to work.
- Reconnect and recover sessions after network interruptions.
- Display message states only when the underlying FCA events or responses reliably confirm them.
- Handle login expiry and recoverable connection errors without silently losing user data.

### Human-controlled messaging behavior
- OmegA Messenger is a manually operated messaging client, not an autonomous messaging bot.
- Outbound messages may be sent only after an explicit user action in the composer or an explicit notification Reply action.
- Background work is limited to session maintenance, receiving events, refreshing local state, and user-requested uploads/replies; incoming events must never trigger an unsolicited outbound message or automatic reply.
- Do not add fake typing, fabricated activity, randomized human-like delays, or mechanisms intended to evade platform detection. No implementation can guarantee how Facebook classifies a third-party client.
- Keep presence updates disabled unless a transparent, user-controlled setting is added and independently reviewed.

### Attachments and notifications
- Plan support for image, video, and file attachments.
- Verify upload, send, receive, and download behavior independently before marking each media type supported.
- Add Android notifications with appropriate user permission handling.
- Treat E2EE and encrypted attachment support as unverified until implementation and interoperability tests prove it.

### Groups
- Display group conversations and participant information when supported by the FCA source.
- Verify group send/receive and metadata behavior before claiming full group support.

## Architecture (target)

1. **Android UI** — screens, navigation, chat list, conversation view, attachment picker, and settings.
2. **Application layer** — authentication state, conversation state, message orchestration, and notification coordination.
3. **FCA integration layer** — a narrow adapter around verified FCA APIs; keep platform-specific code out of the Android UI.
4. **Session store** — encrypted storage for supported session material and non-secret preferences.
5. **Realtime layer** — connection lifecycle, event dispatch, retry/backoff, and session recovery.
6. **Test layer** — unit, integration, and device-level tests.

Architecture remains a native Kotlin Android app with Gradle Kotlin DSL, application ID `com.omega.messenger`, min SDK 26, compile/target SDK 35, and JDK 17. The app is intended to be self-contained on the device, with no required Railway/remote bot service. FCA is bundled as JavaScript and hosted by an embedded Node.js 24 runtime through JNI; the current runtime candidate is a third-party pre-release and has not passed the Android emulator smoke yet. The app only exposes the login form after the local FCA bridge reports ready. SQLite uses an Android-only `node:sqlite` adapter with Node 22 Sequelize integration tests passing; Android runtime validation remains pending. Signal E2EE is still blocked.

## Security and platform constraints

- Never ask users to paste passwords into logs, diagnostics, or issue reports.
- Do not log cookies, access tokens, AppState values, or other session secrets.
- Use Android encrypted storage and restrict exported components.
- Request only permissions required by implemented features.
- Clearly communicate login failures, expired sessions, and unsupported operations.
- Confirm that the chosen Facebook login/session method is permitted and technically supported. Do not imply official Meta API access or platform approval without evidence.

## Implementation milestones

1. Inspect the existing repository, FCA entry points, dependencies, and tests.
2. Confirm the branch base and document the verified FCA capabilities and limitations.
3. Choose the Android stack and establish the application scaffold. **Initial scaffold is now present** under `android/`.
4. Implement secure login and session validation.
5. Implement the chat list and conversation UI.
6. Integrate realtime events, send/receive, reconnect, and session recovery.
7. Add and test attachments, group conversations, and notifications where supported.
8. Add automated tests and run them on supported Node.js/Android environments.
9. Build a debug APK and perform install/login/send/receive acceptance tests on a real device.
10. Prepare a signed release APK only after acceptance tests pass.

## APK build and release checklist

- [ ] Android project and Gradle configuration are present and reproducible.
- [ ] Build tools and SDK versions are recorded.
- [ ] Debug APK builds successfully.
- [ ] APK installs and launches on a supported Android device.
- [ ] Login, session persistence, logout, and expired-session recovery are tested.
- [ ] Message send and receive are tested with real accounts where permitted.
- [ ] Realtime reconnect behavior is tested.
- [ ] Each claimed attachment type is tested end to end.
- [ ] Notifications and runtime permissions are tested.
- [ ] No secrets are present in source, logs, or APK resources.
- [ ] Automated tests and build results are recorded.
- [ ] Release signing and versioning are configured.
- [ ] APK artifact checksum and release notes are recorded.

## Capability status

No feature in this document is considered implemented merely because it is listed here. Record each feature as **Planned**, **In progress**, **Verified**, or **Blocked**, and attach the relevant source path, test, or build evidence before changing its status to Verified.

## Current status

- Android source is maintained on `main` in `octopusworldpro-web/OmegA-messenger-source`. Earlier branch-creation notes are historical only.
- This document defines the Android APK project scope.
- Native Android app code now includes login, encrypted session storage, conversation list, conversation view, message send, attachment picker, event polling, and notification handling. These paths are implementation work and are not yet verified against a real Facebook account.
- User confirmed the target architecture: FCA/runtime and app functionality must be embedded in the APK; no external Railway service should be required.
- GitHub Actions workflow `.github/workflows/android-apk.yml` added to build a debug APK and upload it as a 14-day artifact.
- Repository CI is maintained on this repository's `main` branch. The root Node.js FCA checks are integration/regression checks and do not change the Android source-of-truth policy.
- Android CI run #3 succeeded and uploaded `omega-messenger-debug-apk`; debug APK build is verified by GitHub Actions. Device installation and live account acceptance remain untested.
- Embedded Node.js 24 JNI runtime, bundled FCA module, app-private Unix-domain-socket RPC, and Android Keystore AES-GCM session vault are implemented in source. The emulator smoke is still pending. Login, live MQTT, chat history, send/receive, attachment upload, and notifications have code paths but no real-account/device acceptance evidence yet.

## Repository and CI audit — 2026-12-19

- The FCA package metadata declares Node.js `>=20.0.0` and includes native-sensitive dependencies `@signalapp/libsignal-client` and `sqlite3`, as well as MQTT and HTTP transport packages. The public FCA entry point exports login, session validation, MQTT/realtime, message, thread, attachment, and E2EE APIs. These exports establish source-level capabilities, not Android runtime compatibility.
- The Android app currently contains only a native Kotlin presentation shell. The search control is non-interactive, and the displayed conversations/stories are hard-coded UI placeholders. No account data is loaded and no messages are sent or received.
- Android CI run #2 failed in `android-actions/setup-android@v3`: its setup attempted `sdkmanager tools`, and the runner reported `Warning: Failed to find package 'tools'`. Gradle and APK compilation were skipped; no artifact was produced.
- Commit `21d95cb4fa82407ec0db9db59510df8947c953d5` removes that obsolete setup action and configures the runner's preinstalled Android SDK command-line tools directly. Android CI run #3 was queued after this fix; its result must be checked before declaring the workflow repaired.
- FCA CI run #1813 completed successfully after the documentation audit commit. This verifies the repository's FCA CI suite for that commit, not Android runtime compatibility.
- A Node.js 24.22.1-0 mobile runtime candidate and JNI startup spike have been added. This is a third-party pre-release candidate, not production-verified. The runtime smoke must pass on an emulator and physical device. SQLite/Sequelize and Signal Node-addon compatibility remain separate blockers; do not collect login credentials or advertise live messaging until these dependencies and the security boundary are implemented and tested. See `docs/ANDROID-RUNTIME-COMPATIBILITY.md`.

## Embedded runtime integration spike — 2026-12-20

- Added a JNI bridge that starts Node on a dedicated background thread; it does not run Node on the Android UI thread.
- Added a Node bootstrap RPC server bound to an app-private Unix-domain socket (filesystem namespace, mode `0600`) and a private status file. It reports runtime versions and built-in SQLite availability without exposing account credentials or cookies.
- Android CI now downloads the full Node.js 24.22.1-0 mobile archive, verifies its SHA-256, packages `arm64-v8a` and `x86_64` libraries, builds with NDK 27.3, and attempts an API 35 emulator boot smoke.
- This mobile runtime is a third-party pre-release candidate. It is not accepted as a production dependency until provenance/security review and device validation.
- SQLite/Sequelize now has an Android-only `node:sqlite` adapter; focused driver and Sequelize model/transaction tests passed in Node 22 CI. Android Node 24 database validation is pending. Signal E2EE integration remains blocked. FCA-to-Kotlin RPC, login, realtime messaging, media, and notifications have source implementations but still need emulator and real-account acceptance. Release signing is not configured.
- Detailed compatibility findings and the exact smoke contract: [ANDROID-RUNTIME-COMPATIBILITY.md](ANDROID-RUNTIME-COMPATIBILITY.md).

## Latest Android CI correction — 2026-12-20

- FCA bundle generation now passes in Android CI after excluding unused optional Sequelize dialect drivers from the esbuild bundle.
- The first native compile failed because Node 24 headers use C++20 concepts while the JNI bridge was compiled as C++17. The CMake target and Gradle compiler flags are now set to C++20.
- Current Android CI run #50529602678: FCA bundle build, runtime archive checksum verification, and debug APK compilation have passed; API 35 emulator boot/runtime smoke is still running. Historical run reference from the previous source location (not evidence for the current repository)
- The earlier C++17 failure was fixed by compiling the JNI bridge with C++20. No APK is accepted as runtime-verified until the emulator smoke completes.

## Verified implementation state

| Area | State | Evidence |
|---|---|---|
| Android project scaffold | Present | `android/app/build.gradle.kts`, `AndroidManifest.xml` |
| Messenger-inspired chat home | Presentation only | `MainActivity.kt`; hard-coded placeholders |
| FCA API source | Present in repository | `src/index.ts` exports auth, MQTT, messages, threads, attachments and E2EE APIs |
| On-device Node.js >=20 runtime | In progress; CI pending | Node 24.22.1-0 candidate, JNI bridge and emulator smoke workflow; `docs/ANDROID-RUNTIME-COMPATIBILITY.md` |
| Android SQLite / Sequelize adapter | Implemented; Android validation pending | Android-only `node:sqlite` driver adapter; Node 22 Sequelize model and transaction smoke passes in FCA CI. |\n| Signal E2EE integration | Blocked | FCA Node package uses `@signalapp/libsignal-client`; no published Android Node addon binary. Requires a separately tested Android Signal bridge. |
| Session login and secure session store | Code present; acceptance pending | Session-cookie import only (no password collection); Android Keystore AES-GCM `SessionVault`; no real-account acceptance yet. |
| FCA local bridge and basic messaging | Code present; acceptance pending | `main.js`, `FcaBridgeClient.kt`, `MainActivity.kt`; no real-account acceptance yet. |\n| Attachments and notifications | Partial; acceptance pending | Single attachment send path and notification code; background service, receive/download, and device tests remain. |
| Debug APK | CI build verified | Android CI run #3 succeeded; APK SHA-256 `c009a0f86e40e397ac2e24599d5a06815ae0b5290e81f70d06eb9d7c0d384cdc` |

## Unified popup UI — 2026-12-21

- Added shared native AlertDialog themes for both dark and light appearance: `OmegaDialogDark` and `OmegaDialogLight`.
- Central `dialogBuilder()` now applies the matching rounded OmegA surface, readable text colors, blue accent, and consistent dialog width to message actions, confirmations, input dialogs, group/member actions, and other standard popup dialogs.
- Beta access blocked and Saved-message detail dialogs now use the same shared theme. Update download progress dialogs also use the selected theme.
- Existing purpose-built Beta access, update-available, reaction picker, and Messenger action-sheet layouts retain their custom layouts and matching rounded OmegA styling.
- Android-owned system permission and package-installer screens remain controlled by Android and cannot be themed by the app.
- Source/UI changes are recorded; build and device visual verification must be confirmed by the corresponding Android Actions run before marking the popup redesign verified.


## Update delivery and diagnostic logs — 2026-12-21

- Stable and Beta clients read separate public JSON manifests (`latest-stable.json` and `latest-beta.json`) from the public releases repository's `main` branch. The Android client no longer polls GitHub's rate-limited Releases API for update discovery.
- The Beta and Stable publishing jobs update only their own manifest after the corresponding GitHub Release and APK asset are published. Each manifest records channel, version name/code, release notes, APK URL, and release publication timestamp.
- The client uses the HTTP Date header from the manifest host as the server clock, preserving the existing Stable 7-day and Beta 2-day release-validity calculations.
- Update-check errors shown in Settings are intentionally concise. Detailed updater checks, version results, and failures are written to the app-private diagnostic log, visible under Settings → Debug Logs. Existing logger redaction is retained.
- Stable `0.1.0` has been published as `v0.1.0` with `omega-messenger-stable.apk`; the `latest-stable.json` manifest was successfully published by Android Actions run `50749216061`.

## GitHub Actions APK artifacts

- Beta and Stable workflows upload the built APK directly using GitHub Actions' artifact uploader. GitHub automatically packages each artifact as one downloadable ZIP; there is no manually nested ZIP inside it.
- Download the artifact ZIP from the workflow run's **Artifacts** section and extract the APK inside. Artifacts are retained for 14 days.
- The public Releases repository continues to publish the installable APK directly for app updates.

## Stable release workflow

- Workflow: `.github/workflows/android-release.yml`.
- Stable versions must be strict semantic versions in `X.Y.Z` form (for example `1.0.0`); beta/prerelease suffixes are rejected.
- The workflow supports both a `vX.Y.Z` tag push and a manual `workflow_dispatch` input named `version_name`.
- Before building, it checks the public releases repository and refuses to overwrite an existing stable release tag.
- The release build uses the persistent signing keystore, verifies the APK signature/alignment/ABI, publishes `omega-messenger-stable.apk`, and refreshes `latest-stable.json`.
- Required repository secrets: `ANDROID_KEYSTORE_BASE64`, `ANDROID_SIGNING_PASSWORD`, and `RELEASES_REPO_TOKEN`.
- GitHub only exposes `workflow_dispatch` for a workflow file present on the repository's default branch. The workflow definition is maintained on the authoritative default branch `main`, so its manual `workflow_dispatch` entry point is available from that branch. Stable publishing remains explicit: use the manual version input or a `vX.Y.Z` tag only after acceptance checks. Never treat a successful Beta build as evidence of a Stable release.


## Post-stable prerelease line — 2026-12-21

- Stable baseline: `0.1.0` (tag `v0.1.0`); keep this version and `latest-stable.json` unchanged during Beta development.
- Next prerelease line: `0.1.2-beta.N`, where `N` is the Android Beta workflow run number.
- The Beta workflow remains an automatic debug-APK prerelease publisher and updates only `latest-beta.json`; it does not publish or overwrite Stable releases.
- Gradle's fallback app version is `0.1.1-beta.1`; CI supplies the actual run-numbered version for every Beta build.
- The one-time `[stable-release]` commit marker is not part of ordinary development commits. Do not reuse it for Beta pushes.


## Version and APK validation correction — 2026-12-21

- Beta development has moved to 0.1.2-beta.N; Stable candidate is 0.1.2 and is not published by Beta builds.
- Both Android publishing workflows calculate versionCode as greater than the current UTC epoch value and greater than the highest versionCode in both published channel manifests. This prevents a Stable APK from being a downgrade relative to a newer Beta APK.
- Before publishing, both workflows verify the APK signature, zip alignment, package ID, exact version name/code, Android SDK metadata, arm64 ABI, ZIP integrity, and SHA-256.
- The Beta workflow publishes only latest-beta.json; the Stable workflow publishes only latest-stable.json. Stable remains a separate release after Beta acceptance.
- APK installation and in-app acceptance still require a physical-device check; CI metadata/signature validation alone is not a claim of device acceptance.


## Cross-channel update handling — 2026-12-21

- The Settings update checker evaluates the selected channel's release manifest independently of the installed channel.
- A release is reported as already installed only when its version name matches the installed package and its version code is not newer.
- If the selected channel's manifest points to a lower/equal version code with a different version name, the app explains that Android blocks an in-place downgrade instead of incorrectly reporting that the selected channel is already installed.
- A channel switch is installable when the target channel publishes a package with a version code greater than the installed package. Both Beta and Stable workflows must continue allocating version codes above the maximum recorded in both channel manifests.
- Existing app data is preserved by an ordinary in-place update. Do not ask users to uninstall the app to switch channels.
- The currently published Stable package may be older than an already-installed Beta package; publishing a newer Stable release is required before Android can switch back to it. The same monotonic version-code rule applies to Stable-to-Beta updates.
