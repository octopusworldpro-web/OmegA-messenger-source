# Android Runtime Compatibility Spike

## Scope

This document records the first on-device Node runtime integration experiment for the standalone OmegA Messenger APK. It does not claim that FCA login or Messenger messaging is operational.

## Selected runtime candidate

- Runtime project: `fogtape/nodejs-mobile`
- Candidate tag: `v24.22.1-0`
- Upstream Node version: `v24.22.1`
- Candidate status: **pre-release mobile build**, not an official Node.js Android distribution.
- Android archive: `nodejs-mobile-android-24.22.1-0.zip`
- SHA-256: `d6fd9f610fe5d81fede8f0d400c5a62723247725a19831835f15abf4f0604250`
- Runtime flavor: full. The lite flavor omits `node:sqlite`; full is required for the planned SQLite compatibility investigation.
- ABIs packaged in this app spike: `arm64-v8a` and `x86_64`.
- Android toolchain: NDK `27.3.13750724`, CMake `3.22.1`, JDK 17, Gradle 8.13.

The archive is downloaded during CI, checksum-verified, and not committed to Git. CI extracts `libnode.so` and the Node headers, then builds a small JNI bridge around `node::Start`. The Node event loop runs on a background thread, not on Android's UI thread.

## Runtime smoke

The Android app copies `main.js` and the FCA bundle into its private app storage and starts the embedded runtime. The JNI layer sets `OMEGA_RUNTIME_STATUS_PATH`, `HOME`, and `TMPDIR`. The script:

- records Node, mobile-build, N-API, platform, and architecture versions;
- checks whether `node:sqlite` is present;
- starts a JSON-line RPC server on an app-private Unix-domain socket with filesystem permissions `0600`;
- exposes login, thread-list, message-history, send, mark-read, event-poll, and logout methods through that local socket;
- writes a status record to app-private storage. Session cookies are returned only to the Kotlin app and stored using Android Keystore AES-GCM; the RPC server does not write credentials to logs or its status file.

The Android workflow builds both supported ABIs and launches the APK in an x86_64 API 35 emulator. The JNI bridge is compiled with C++20 because Node 24 headers use concepts. The workflow passes this stage only when the app logs `OMEGA_NODE_RUNTIME_READY`. A green build alone is not proof of runtime boot; the emulator smoke must pass.

## Known blockers after the runtime spike

1. **Sequelize SQLite driver:** FCA initializes Sequelize with the `sqlite` dialect. The FCA branch now contains an Android-only adapter that maps Sequelize v6's callback-shaped `sqlite3` calls to Node 24's built-in `node:sqlite`; desktop FCA continues using the existing `sqlite3` driver. Focused adapter and Sequelize model/transaction integration tests now pass in the Node 22 CI test stage using built-in `node:sqlite`. Android Node 24 runtime validation and full FCA persistence/realtime acceptance remain pending.
2. **Signal Node addon:** FCA's E2EE adapter consumes `@signalapp/libsignal-client`. Signal's published Node package supplies Windows, macOS, and Debian-flavored Linux binaries, not Android N-API binaries. Android's official `libsignal-android` library is a separate Java/JNI API and is not a drop-in replacement for the Node package. A tested bridge/adapter is still required before E2EE can be enabled.
3. **FCA integration:** the app-private Node-to-Kotlin RPC bridge, cookie-only session import screen, Android Keystore session vault, and account identity response now have source implementations. The app deliberately does not collect Facebook passwords or enable the FCA password-login fallback. They remain unverified until emulator boot and real-account acceptance tests pass.
4. **Messenger acceptance:** real login, MQTT event receiving, send/receive, read/delivery receipts, group conversations, attachment upload/download, notifications, reconnect, and E2EE interoperability still need end-to-end tests. E2EE is explicitly disabled in the current Android bridge.
5. **Runtime supply chain:** the selected mobile runtime is a pre-release build from a third-party fork. It is a compatibility candidate only; do not use it for a public release until provenance, maintenance, security, licensing, reproducible build, and physical-device validation have been reviewed.

## Security rules

- Never put credentials, cookies, AppState, access tokens, or encryption keys in the health endpoint, status file, or logcat.
- Keep the local bridge bound to loopback only; never expose it on `0.0.0.0`.
- Store session secrets only in Android Keystore-backed encrypted storage once the login implementation exists.
- Do not enable FCA login until the runtime, database driver, session boundary, and recovery behavior are validated.

## Evidence policy

Status values are not upgraded to Verified from source inspection alone. Required evidence:

| Area | Evidence required |
|---|---|
| Node runtime packaging | Archive checksum, APK contents, ABI checks |
| Node runtime boot | Emulator boot smoke and physical-device smoke |
| SQLite | Android driver integration plus FCA persistence tests |
| Signal | Android implementation parity plus known-answer/interoperability tests |
| FCA login | Account identity, cookie/session validation, logout and expiry tests |
| Messaging | Real account send/receive and MQTT reconnect acceptance |
| Release | Signed APK, repeatable build, checksum, install/upgrade test |

## FCA test evidence — 2026-12-20

- FCA CI run #50529616976 passed on both Node.js 20 and Node.js 22, including TypeScript, lint, package dry-run, security/dependency audit, and SQLite native source build.
- The Node 22 test log explicitly reports: `Android node:sqlite Sequelize-driver and ORM integration smoke passed.`
- Run: https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/50529616976

## Current status

The JNI bridge, health smoke, and Android-only `node:sqlite`/Sequelize adapter have been added to the `messenger` branch. CI is configured to download and verify the runtime candidate, build the APK, and boot it in an emulator. The Node 22 Sequelize integration test is green; Android Node 24 runtime boot and database compatibility remain **Pending verification** until the emulator smoke and on-device FCA persistence tests pass. The application is not yet a complete Messenger client.
