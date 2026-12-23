# OmegA Messenger documentation

## Authoritative Android source

- Repository: https://github.com/octopusworldpro-web/OmegA-messenger-source
- Required branch: `main`
- Android project: `android/`
- Project overview: [../README.md](../README.md)
- Android build, architecture, release and verification policy: [ANDROID-APK.md](ANDROID-APK.md)
- Runtime compatibility notes: [ANDROID-RUNTIME-COMPATIBILITY.md](ANDROID-RUNTIME-COMPATIBILITY.md)

All OmegA Messenger Android source changes, fixes, tests, documentation and GitHub Actions changes must be made in this repository on `main`. Do not use `octopusworldpro-web/OmegA-FCA-test`, its `messenger` branch, or any other repository as the Android source of truth.

## Documentation scope

Some files in this directory describe the Node.js FCA package and its historical investigations. Those documents are scoped to the FCA package only; they do not change the authoritative Android repository or branch. Keep Android-specific instructions in [ANDROID-APK.md](ANDROID-APK.md).

## Working rules

1. Confirm repository is `octopusworldpro-web/OmegA-messenger-source` and branch is `main` before every Android task.
2. Inspect the current Android source and related tests before editing.
3. Preserve existing features and file-detection behavior. Make minimal, reviewable changes.
4. Verify syntax, build compatibility and relevant tests after changes. Never claim a fix without evidence.
5. Do not change Stable release state unless explicitly requested. Beta notes are cumulative in `android/WHATS-NEW-BETA.md`.
6. Never commit secrets, cookies, AppState, passwords, signing material, or populated secret files. NPM publishing is not part of the Android workflow; do not add `NPM_TOKEN`.
7. Keep all outbound messaging explicitly user-initiated. Do not add unsolicited messages, automatic replies, or platform-detection evasion.

## Source of truth

Use current implementation on `main`, tests for that implementation, and CI results for the exact commit. Historical notes and documentation do not override current source or test evidence.
