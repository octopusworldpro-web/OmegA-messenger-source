# OmegA-FCA 0.2.6-beta.4 — validation and release gates

**Package version in branch metadata:** `0.2.6-beta.4`  
**Working branch:** `investigation/autoseen/logout`  
**Repository:** `octopusworldpro-web/OmegA-FCA-test`

## Candidate scope

The package metadata identifies beta.4 as the current branch snapshot. The E2EE Messenger service includes reconnect-aware transport handling and direct/group send paths. Do not infer that all live send paths are accepted solely from source presence.

## Required automated checks

Run and record results for the exact commit:

- `npm ci --no-audit --no-fund`
- Compatibility patch step used by CI: `node scripts/patch-node-gyp-tar8.cjs`
- `npm test`
- `npm run typecheck`
- `npm run lint`
- `npm pack --dry-run`
- `npm audit --audit-level=high`
- Native SQLite source rebuild used by CI.

The GitHub Actions workflow currently defines Node.js 20 and 22. A previous commit's green run is not evidence for the current commit. The CI status for the exact current branch tip must be checked before publication.

## Live acceptance still required

Record separate evidence for:

- Authorized Facebook session login and persistence.
- Sustained MQTT connection and recovery after a transient disconnect.
- Normal FCA incoming and outgoing messages.
- E2EE connection and authenticated Messenger Noise transport.
- Incoming E2EE decrypt and FCA Inbox callback delivery.
- Outgoing E2EE direct-message send and Messenger acknowledgement after reconnect.
- GoatBot integration behavior, if the package is being evaluated with that bot.
- Runtime logs showing no unexpected session invalidation or plaintext downgrade.

Historical runtime evidence showed incoming E2EE decrypt success, while an outgoing send had previously failed with a closed Noise WebSocket. The outgoing path must be re-tested after the reconnect-aware send change; do not mark it accepted without current acknowledgement evidence.

## Publish boundary

This document does not create a tag or release, publish to npm, change dist-tags, deploy to Railway, or modify a bot repository. Those are separate operator actions and require explicit authorization after all gates pass.

Before publication, verify the exact commit, fresh CI result, package contents, npm registry version and intended dist-tag. Do not assume a beta tag push is harmless: inspect the workflow because a version-tag push may trigger automated publication.
