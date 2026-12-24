# OmegA Messenger — Repository Instructions

## Authoritative source lock

- Repository: `octopusworldpro-web/OmegA-messenger-source`
- Branch: `main` only
- Android project: `android/`
- Remote URL: `https://github.com/octopusworldpro-web/OmegA-messenger-source.git`

This is the sole source of truth for OmegA Messenger Android development. Never switch to, clone for active Android work, or commit Android changes to `octopusworldpro-web/OmegA-FCA-test` or its `messenger` branch. The Node.js FCA package at this repository root is a separate package component used by the Android integration; it does not change this repository/branch policy.

## Mandatory start-of-task checks

1. Confirm repository is exactly `octopusworldpro-web/OmegA-messenger-source`.
2. Confirm branch is exactly `main`.
3. Inspect the current working tree and relevant Android source/tests before editing.
4. If repository or branch is wrong, stop and switch to the authoritative repository and branch before any edit.
5. Read `README.md`, `docs/README.md`, and the relevant sections of `docs/ANDROID-APK.md` before substantial Android work.

## Change discipline

- Obtain the user's approval before code edits or commits; a direct instruction such as “Kor” after a proposed change is approval for that proposed scope.
- Preserve existing features, behavior, and file-detection logic. Make the smallest safe change.
- Compare old and new content before replacing files. Do not rewrite unrelated files.
- Verify syntax, build compatibility, and relevant tests after editing. Report exact evidence; never claim a build, test, release, or feature is verified without evidence.
- Do not perform destructive database, repository, or file operations without explaining the impact and obtaining explicit confirmation.
- Do not silently change app architecture, release channel, versioning, or update behavior.

## Android app rules

- Android source lives under `android/`; inspect actual source/configuration rather than relying on stale notes.
- Keep Android app work separate from unrelated Node.js FCA package maintenance, while preserving the FCA integration needed by the app.
- Stable and Beta are separate channels. Do not publish Stable unless explicitly requested.
- `android/WHATS-NEW-BETA.md` keeps the cumulative changes since the latest Stable release under `## Pending changes for the next Stable release`.
- The same file's `## Next Beta release notes` section records only changes in the next Beta build. The current `.github/workflows/android-apk.yml` Beta release body is maintained explicitly in the workflow and does not dynamically consume this Markdown section; keep both synchronized. Update the Beta section for each build and clear it after publication. Never copy the entire cumulative Stable-pending list into a single Beta release.
- NPM publishing is not required for this Android project. Never add or request `NPM_TOKEN`.

## Secrets and security

- Never print, commit, or place credentials in source, logs, documentation, APK assets, or chat. This includes keystores, passwords, cookies, AppState, 2FA seeds, API keys, and populated secret files.
- Use GitHub Actions secrets by name only; do not claim a secret exists unless independently verified.
- Never ask the user to paste secret values into chat.
- Keep outbound messaging explicitly user-initiated. No unsolicited messages, autonomous auto-replies, or outbound actions triggered solely by incoming events.
- Do not implement techniques to evade Facebook automated-behavior detection or disguise automation as human activity.
- Treat platform checkpoints and security challenges as user-resolved stop conditions.

## Documentation precedence

The current source and tests on `main` take precedence over historical notes. Historical documentation must be clearly labelled and must never redirect Android work to another repository or branch.
