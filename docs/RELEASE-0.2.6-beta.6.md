# OmegA-FCA 0.2.6-beta.6 — validation and release gates

**Package version:** `0.2.6-beta.6`  
**Working branch:** `investigation/autoseen/logout`  
**Repository:** `octopusworldpro-web/OmegA-FCA-test`

## Candidate scope

Beta.6 carries the legacy FCA direct E2EE outgoing attachment routing into the existing Messenger media encryption/upload service, supported stream-chunk normalization, regression coverage, and the FCA-side AutoSeen bridge. The GoatBot repository is not modified.

## Automated validation

The predecessor source commit `2b56550bdd86b004873d5c6508a33666941a7fac` passed GitHub Actions run `50491391399` on Node.js 20 and 22. Both jobs completed build/full tests, TypeScript, lint, package dry-run, high-severity dependency audit, and SQLite native source build successfully.

**A fresh CI run for the exact beta.6 commit is mandatory.** The predecessor run does not validate the beta.6 metadata/documentation commits.

## Known limitations and live acceptance

- Incoming encrypted media conversion into the legacy callback attachment shape is not integrated.
- Outgoing encrypted media requires original attachment bytes; pre-uploaded plaintext attachment IDs cannot be re-encrypted.
- Reply-to-media, sticker IDs, forwarding, mentions and emoji/location metadata are unsupported by this E2EE send route and return explicit errors; no plaintext fallback is used.
- Multiple attachments are sent sequentially; the caption applies to the first attachment only.
- AutoSeen source bridge and regression coverage do not prove that Messenger visibly accepts a read receipt.
- Authorized live tests are still required for Facebook login/session stability, MQTT recovery, normal FCA send/receive, E2EE outgoing text/media acknowledgement, visible Seen state, and GoatBot acceptance.

## Publish boundary

This candidate preparation does not publish to npm, alter dist-tags, create a Git tag/GitHub release, deploy to Railway, or modify GoatBot. Before any publication, verify the exact candidate CI, package contents, registry version/tag state and intended beta dist-tag. A matching version-tag push may trigger the repository's automated npm publish workflow; do not create it without explicit operator approval.
