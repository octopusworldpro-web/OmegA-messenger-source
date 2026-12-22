## [0.2.6-beta.6] - 2026-12-19

### Fixed and changed

- Route legacy FCA direct E2EE attachment sends through the existing Messenger media encryption/upload service; support Buffer, Uint8Array, Buffer JSON and readable-stream payloads, preserve filename/MIME/dimensions/duration/voice metadata, and send multiple attachments sequentially.
- Normalize supported stream chunks (Buffer, string, Uint8Array and ArrayBuffer) before media upload; reject unsupported chunk types explicitly.
- Add regression coverage for legacy text-path preservation, E2EE media routing, captions, multiple attachments, callback behavior, and no plaintext fallback.
- Carry forward the FCA-side AutoSeen/read-receipt bridge and its regression coverage; live visible Seen acceptance remains unverified.

### Validation and release boundary

- Previous source candidate commit `2b56550bdd86b004873d5c6508a33666941a7fac` passed the full configured Node.js 20 and 22 workflow, including build/tests, TypeScript, lint, package dry-run, high-severity dependency audit, and SQLite native source build (run `50491391399`).
- This beta.6 metadata/documentation commit requires its own fresh CI run; do not treat the previous run as validation of this exact commit.
- Incoming encrypted media attachment conversion into the legacy callback attachment shape remains incomplete. Pre-uploaded plaintext attachment IDs cannot be re-encrypted; the E2EE route requires original bytes. Reply-to-media, sticker IDs, forwarding, mentions and emoji/location metadata remain unsupported by this route and fail explicitly rather than silently dropping metadata or falling back to plaintext.
- Live Messenger outgoing media acknowledgement, visible AutoSeen acceptance, and full GoatBot acceptance remain unverified.
- No npm publication, dist-tag change, Git tag/GitHub release, or Railway deployment is included in this candidate preparation.

---

## [0.2.6-beta.4] - 2026-12-18

### Fixed

- Add reconnect-aware waiting before sending E2EE direct text so a send does not immediately race a recovering Messenger Noise WebSocket.
- Preserve compatibility with legacy/injected socket adapters that do not expose the optional connection-state method.
- Update the reconnect regression test to await the service connection contract instead of relying on a fixed delay.

### Validation and release boundary

- The reconnect/send behavior has regression coverage in the repository test suite.
- The latest branch-tip CI result must be checked for the exact commit before this candidate is described as CI-validated.
- Incoming E2EE decrypt was observed in earlier authorized runtime logs; outgoing encrypted send acceptance after reconnect still requires fresh live acknowledgement evidence.
- This changelog entry does not claim npm publication, tagging, GitHub release creation or Railway deployment.

---

## [0.2.6-beta.2] - 2026-12-17

### Changed

- Carry forward the beta.1 candidate's sanitized Messenger E2EE device-registration HTTP failure diagnostics and sensitive-value redaction.
- Fix the E2EE device-registration regression test assertions to match the sanitized `responseBodyBytes` diagnostic field while continuing to reject leaked secret values.
- Synchronize package and lockfile metadata for the beta.2 candidate.

### Validation and release boundary

- The beta.1 CI failure caused by outdated test expectations is addressed; a fresh Node.js 20/22 CI run and package dry-run must pass on this exact beta.2 commit.
- Facebook's HTTP 404 root cause and live E2EE device registration remain unresolved/unverified.
- Not published to npm, not tagged, and not deployed.

---

## [0.2.6-beta.1] - 2026-12-17

### Changed

- Prepare the next beta candidate from the current `investigation/autoseen/logout` branch.
- Include sanitized Messenger E2EE device-registration HTTP failure diagnostics, exposing response metadata and safe JSON error identifiers without logging CATs, cookies, tokens, or raw response bodies.
- Add regression coverage for diagnostic extraction and sensitive-value redaction.

### Validation and release boundary

- This is release metadata preparation; the full Node.js 20/22 CI matrix and package dry-run must pass on this exact candidate commit before it is considered validated.
- Facebook's HTTP 404 root cause and live E2EE device registration remain unresolved/unverified; the diagnostics are intended to capture safe server-side evidence.
- Not published to npm, not tagged, and not deployed.

---

## [0.2.5] - 2026-12-16

### Stable release candidate

- Promote the beta.4 source candidate to stable package version `0.2.5`; this commit changes release metadata and documentation, not runtime source behavior.
- Carry forward per-login CookieJar isolation and the exported `createCookieJar()` helper.
- Carry forward reconnect-path handling for transient sequence-bootstrap transport failures and centralized definitive Facebook authentication-failure classification.
- Carry forward stale session retry/snapshot suppression after definitive authentication rejection and safe MQTT force-cycle gating.
- Retain the Node.js 20/22 compatibility backport for node-gyp 12 with tar 8.0.5.

### Validation

- Beta.4 source candidate passed Node.js 20 and 22 CI in [run 49746107589](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/49746107589), including build/full tests, TypeScript, lint, package dry-run, the configured high/critical audit gate, and forced SQLite native source rebuild.
- A fresh branch-tip CI run is required for this stable-version metadata/documentation commit; do not treat the prior beta.4 run as validation of this commit.
- The audit gate's high/critical threshold does not establish that low/moderate advisories are absent.
- Live Facebook login, sustained MQTT operation, GoatBot runtime acceptance, and the 24-hour Staging soak remain unverified.

### Release boundary

- Stable version metadata is prepared as `0.2.5` on `investigation/autoseen/logout`.
- No npm publication, npm dist-tag change, Git tag/GitHub release, Railway deployment, or GoatBot source change is included.
- The matching version-tag push triggers the repository's npm publish workflow; create `v0.2.5` only after operator approval and completion of the release gates.

---

## [0.2.5-beta.4] - 2026-12-14

### Fixed

- Give every FCA login attempt its own CookieJar instead of sharing one module-level jar across concurrent login/recovery attempts.
- Export `createCookieJar()` for integrations that need an isolated cookie store.
- Keep transient sequence-bootstrap transport failures in the reconnect path rather than misclassifying them as Facebook authentication rejection.
- Centralize definitive Facebook authentication-failure classification across MQTT, sequence bootstrap, and guarded HTTP handling.
- Stop stale session snapshot/retry activity after a definitive authentication rejection.
- Preserve safe MQTT force-cycle gating so periodic cycling does not tear down a listener before initial synchronization or while it is disconnected/reconnecting.
- Add a guarded Node.js 20/22 CI compatibility backport for node-gyp 12 with tar 8.0.5, preserving the supported Node.js 20 baseline.

### Validation

- Latest branch-tip GitHub Actions run [49746107589](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/49746107589) passed on Node.js 20 and 22.
- Both matrix jobs passed dependency installation, compatibility backport, build, full test suite, TypeScript, lint, npm package dry-run, `npm audit --audit-level=high`, and forced SQLite native source rebuild.
- Security gate passed with no high/critical audit findings. The gate threshold does not imply that all low/moderate advisories are absent.
- Package dry-run is validation only; it does not publish the package or create a downloadable release tarball.
- Live Facebook login, sustained MQTT operation, and the 24-hour stability soak are not yet verified. These require authorized Staging deployment and runtime observation.

### Release boundary

- Package metadata is prepared as `0.2.5-beta.4`.
- No npm publication, dist-tag change, GitHub release/tag creation, Railway deployment, or GoatBot source change is included in this preparation.
- Publish only after operator review; treat live session stability as pending until Staging acceptance is completed.

---

## [0.2.4] - 2026-11-29

### Stable release candidate

- Promote the beta.11 code line to the stable 0.2.4 version after Node.js 20 and 22 CI passed on the final source/log-cleanup commit.
- Accept Messenger PreKey IQ responses when the optional One-Time PreKey container is absent, while continuing to validate required registration, identity and signed-prekey data.
- Add privacy-safe PreKey response-shape diagnostics and suppress only repetitive successful E2EE inbox lifecycle logs: E2EE_TRANSPORT_DECODED, FCA_INBOX_CALLBACK_INVOKED, and E2EE_MESSAGE_EMITTED. Warnings, errors and other diagnostics remain visible.
- Node.js 20/22 CI run [46263716024](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/46263716024) passed dependency/security audit, build and full tests, TypeScript, lint, and package dry-run on both versions.
- Live incoming E2EE Inbox DM was confirmed in Railway logs: `NOISE_MESSAGE_RECEIVED` → `E2EE_DECRYPT_SUCCEEDED` → `FCA_INBOX_CALLBACK_INVOKED` → `E2EE_MESSAGE_EMITTED`. This is a confirmed live receive/decrypt/delivery success.
- The separately tested outgoing encrypted-reply path had failed in the captured run at Messenger PreKey response parsing. The optional One-Time PreKey parser fix is covered by CI, but live outgoing reply acceptance after that fix remains unverified. Do not describe the already-confirmed incoming DM path as unverified.
- DM typing-indicator behavior is deferred for a separate fix. This release does not claim acceptance of every FCA fork or the integrating-bot runtime. No Railway deployment is included in this release preparation.

### Release boundary

- Package metadata is prepared as 0.2.4; publication and Railway deployment require separate authorization.
- Preserve existing Signal identity/session data; no reset or credential operation is part of this release.

---

## [0.2.4-beta.11] - 2026-11-29

### Fixed
- Carry forward the optional One-Time PreKey container parser fix: Messenger responses without the optional container are accepted when required registration, identity and signed-prekey data are present.
- Include privacy-safe PreKey IQ response-shape diagnostics to aid live troubleshooting.
- Regression test covers the missing optional One-Time PreKey container.
- CI validation of the latest candidate is pending; live Messenger reply acceptance remains unverified.

## [0.2.4-beta.10] - 2026-11-29

### Fixed
- Allow Messenger PreKey IQ responses to omit the One-Time PreKey node/container; the bundle continues with validated identity and signed-prekey data and sets the optional one-time prekey to undefined.
- Add regression coverage for a response containing user, registration, identity and signed prekey but no one-time key node.
- CI passed for the parser fix and regression test commit `ecc9568aa38c8a565cc9a1d514914855a901676a` in run [46261091631](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/46261091631).
- Live Messenger reply acceptance is not yet confirmed; publish/deploy and runtime test remain pending.

### Diagnostics (carried forward)

### Changed
- Add privacy-safe diagnostics to Messenger PreKey IQ response parsing. When the required `user` or `key` node is absent, the error now identifies the missing node and reports only the sanitized response node shape.
- Keep PreKey response diagnostics free of identity-key bytes, signed-prekey material, signatures, ciphertext, and other binary payload contents.
- Preserve the existing optional one-time PreKey behavior; this diagnostic release does not change session establishment or message encryption logic.

### Tests
- Add regression cases for PreKey IQ responses missing the `user` node or the `key` node.
- Verify diagnostic output reports the sanitized node shape and does not expose secret or cryptographic payload material.

### Validation and release boundary
- Diagnostic implementation commit `fbc26b92a2af2ae73f71b58166db509723e5ec50` and regression-test commit `e911165c148523760298a117db047370137bc559` passed OmegA-FCA CI run [46258652712](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/46258652712).
- This release adds observability only. It does not claim to fix live Messenger outgoing E2EE replies or the missing PreKey bundle response.
- npm publication, Railway deployment, and live Messenger diagnostic capture remain pending.

---

## [0.2.4-beta.9] - 2026-11-29

### Fixed
- Align all direct-message libsignal v0.70.0 calls with the official API argument order; remove the extra local ProtocolAddress that shifted native store arguments and caused the `getSession` callback downcast failure.
- Return the boolean required by libsignal from `IdentityKeyStoreAdapter.saveIdentity`.
- Make `SessionStoreAdapter.getExistingSessions` return only available sessions instead of failing when a requested session is absent.

### Tests
- Add a real two-runtime libsignal integration round-trip: PreKey session establishment, Alice-to-Bob encrypted DM/decrypt, and Bob-to-Alice encrypted reply/decrypt.
- Update FCA API argument-order fixtures and callback/session-store regression coverage.

### Validation and release boundary
- Source fix commit [a67dae5](https://github.com/octopusworldpro-web/OmegA-FCA-test/commit/a67dae5cbb8e750ed820b55b5efb476fff0dbcab) passed Node.js 20 and 22 CI, including dependency/security audit, full tests, TypeScript, lint, and npm package dry-run ([run 46252373409](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/46252373409)).
- The beta.9 metadata/documentation commit is being validated separately by its own CI run.
- This validates the libsignal runtime round-trip, not live Facebook Messenger interoperability. npm publication, Railway redeployment, and live Inbox DM acceptance remain pending.

---

## [0.2.4-beta.8] - 2026-11-29

### Changed
- Carry forward the Direct DM startup decoupling from optional Signal group APIs introduced in beta.7.
- Add sanitized diagnostics for `E2EE_NODE_PROCESSING_FAILED`, exposing the exception name and safe message while redacting long numeric identifiers and base64-like payloads.

### Tests
- Add regression coverage for sanitized processing-error diagnostics and redaction.

### Validation and release boundary
- This is a beta candidate prepared from the current E2EE investigation branch; fresh CI, full test suite, typecheck, lint, and package dry-run must pass before publishing.
- The diagnostic update identifies the failing processing stage; it does not itself prove that live Messenger DM decryption or Inbox delivery is fixed.
- Not published to npm and not deployed to Railway. Live Messenger DM acceptance remains pending.

---

## [0.2.4-beta.7] - 2026-11-29

### Fixed
- Prevent the prekey publisher from evaluating the lazy Signal group runtime while building the Facebook prekey upload.
- Defer Messenger group Sender-Key and group-media initialization until a group operation is requested, keeping Direct DM startup independent of optional group APIs.
- Preserve valid direct-message payload handling when unsupported group distribution metadata is present.

### Tests
- Add regression coverage for prekey publication with an unavailable group runtime.
- Add Direct DM send/receive and service-startup coverage with the installed libsignal runtime and existing group snapshots.

### Validation and release boundary
- Source commit `43d8ee0712b8f07fc8f22fd1ce1f749108b5c034` was reported by the maintainer as CI-passing; this metadata candidate must receive its own CI run.
- This is a beta candidate only. It has not been published to npm or deployed to Railway.
- Live Messenger DM acceptance remains pending; CI and synthetic tests do not prove live Messenger interoperability.

---

## [0.2.4-beta.4] - 2026-11-29

### Changed
- Prepare the beta.4 candidate with the beta.3 source implementation unchanged; no additional protocol behavior is claimed in this version bump.
- Carry forward the CAT parsing/registration diagnostics and regression coverage from beta.3 for the next live validation cycle.

### Validation notes
- This candidate requires fresh Node.js 20/22 CI and package dry-run before release.
- The Facebook ICDC HTTP 414 fix remains unverified against a live Messenger session. E2EE Inbox acceptance is still pending; do not treat this candidate as a confirmed live fix.

---

## [0.2.4-beta.3] - 2026-11-29

### Fixed
- Send the opaque Messenger CAT as canonical base64 in both ICDC registration requests; stop decoding CAT bytes as UTF-8 for the initial device-list fetch.
- Add sanitized ICDC HTTP failure diagnostics with response URL path, redirect state, request body byte length, and form field names only. Query strings, CAT, cookies, and response bodies are never logged.
- Add regression coverage for non-UTF-8 CAT bytes and HTTP 414 diagnostic redaction.

### Validation notes
- Node.js 20/22 CI and live Messenger acceptance are pending for this candidate.
- HTTP 414 must be rechecked on Railway; the corrected request encoding is a source-level fix candidate, not yet a confirmed live resolution.

---
## [0.2.4-beta.2] - 2026-11-28

### Fixed
- Normalize Messenger CAT responses from raw JSON text, Buffer payloads, parsed GraphQL objects, and Axios-style HTTP response envelopes.
- Preserve sanitized HTTP response metadata for CAT failure diagnosis without exposing response bodies, CAT values, cookies, or tokens.
- Expand CAT regression coverage for parsed responses, GraphQL errors, malformed/missing CAT, and unsupported bodies.

### Validation
- GitHub Actions [run 46153968813](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/46153968813) passed on Node.js 20 and 22: dependency/security audit, build/full tests, TypeScript, lint, and package dry-run.
- Live Facebook CAT, device registration, Messenger Inbox receive, and encrypted reply acceptance remain unverified.

- Fixed legacy GoatBot `api.unsendMessage(messageID[, callback])` compatibility by resolving the thread ID from the Messenger reaction event before the handler runs.
- Added bounded reaction message/thread lookup and regression coverage for callback-style and explicit-thread unsend calls.

## [0.2.3] - 2026-11-28

### Added

- Enable authenticated Messenger Noise transport by default when E2EE is explicitly enabled, allowing the native Messenger Inbox path to initialize without a separate `options.facebook` object. An explicit `facebook: false` retains local-only Signal runtime behavior.
- Add regression coverage for default Messenger transport activation and the explicit local-only opt-out.
- Honor GoatBot `config.json` Humanizer timing: `humanizer.delayMs` maps to FCA `reactDelayMs`, and `humanizer.cooldownMs` controls per-thread minimum spacing.
- Document the Humanizer timing contract and E2EE Inbox investigation findings.

### Validation

- Latest source-code commit passed GitHub Actions on Node.js 20 and 22 ([run 46138729592](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/46138729592)): dependency/security audit, build, full tests, TypeScript, lint, and package dry run.
- CI for the release metadata/version update is running separately; its result must be checked before publishing.
- Live Messenger Inbox DM/reply and GoatBot runtime acceptance remain pending. This release does not claim live Facebook interoperability has been verified.
- Not yet published to npm or deployed to Railway by this preparation.

---

## [0.2.3-beta.7] - 2026-11-28

### Changed

- Prepare the next beta candidate with synchronized package and lockfile metadata.
- Carry forward the beta.6 source-level E2EE Inbox callback bridge, bounded pre-listener DM queue, duplicate/retry handling, sender-thread mapping, and FCA storage-directory compatibility fix.

### Validation notes

- No new runtime source changes are introduced by this version-only candidate update; the included source fixes are the same ones previously validated for beta.6.
- Source/test CI passed on Node.js 20 and 22 in [run 46115370942](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/46115370942). The beta.7 metadata commit requires its own fresh CI run and package dry-run.
- GoatBot runtime integration and real Messenger Inbox DM/reply acceptance remain pending. This candidate does not claim live Messenger interoperability or production readiness.
- Not published to npm and not deployed to Railway.

---

## [0.2.3-beta.6] - 2026-11-28

### Added

- Bridge decrypted native Messenger E2EE direct messages into the existing middleware-wrapped FCA `listenMqtt` callback.
- Buffer early inbound DMs until a callback is attached; add bounded queue flushing, stanza/payload deduplication, sender-thread mapping, group exclusion, and privacy-safe inbox diagnostics.
- Add regression coverage for callback lifecycle, duplicate/retry handling, pre-listener delivery, and direct-message routing.

### Fixed

- Resolve an existing E2EE storage directory to its `signal.store` file while preserving explicit file-path behavior, fixing the GoatBot/FCA directory-versus-file contract mismatch that caused `EISDIR` during E2EE initialization.
- Add regression coverage that creates and reopens a Signal store using an existing account directory.

### Validation notes

- GitHub Actions run [46115370942](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/46115370942) passed on Node.js 20 and 22 for the candidate commit: dependency/security audit, build and full tests, TypeScript check, lint, and package dry run.
- Candidate includes the source-level Inbox bridge and FCA storage-path compatibility fix. GoatBot runtime integration and real Messenger Inbox DM/reply acceptance remain pending.
- This is an unpublished beta candidate; no live Messenger interoperability or production readiness is claimed.


### Documentation

- Add a four-step Messenger E2EE implementation roadmap with acceptance checks, safety constraints, and explicit integration status.
- Update E2EE status documentation and the README license badge for AGPL-3.0-or-later.

---

## [0.2.3-beta.5] - 2026-11-28

### Added

- Complete the four-step native Messenger E2EE implementation for the documented offline source, integration, deterministic-fixture, and CI scope.
- Add authenticated Messenger Noise/WA-binary transport, peer-device discovery, direct and group encrypted text, durable encrypted outbox recovery, acknowledgement/retry handling, and Sender Key rotation.
- Add native encrypted image, video, audio/voice, and document media crypto, upload, message payload, receive, and integrity-checked download paths.

### Changed

- Synchronize package and lockfile versions for the beta.5 candidate.
- Correct README release status, license metadata, and E2EE implementation boundaries.
- Set the project package license to `AGPL-3.0-or-later` (beta.4 package metadata was `Apache-2.0`); the original Apache-2.0 upstream component notices remain in `NOTICE`. Review `LICENSE` and `NOTICE` before upgrading or redistributing.
- Expand CI validation to Node.js 20 and 22 and document the beta.5 release gates.

### Validation notes

- GitHub Actions run [46051824966](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/46051824966) passed on beta.5 candidate commit `805ee04cac0dd51f3bd57dc402fee997348c9615`: dependency/security audit, build and full tests, TypeScript check, lint, and package dry run on Node.js 20 and 22.
- Live Facebook/Messenger device, message, and media-CDN interoperability remains deferred and unverified. This beta does not claim production readiness.

## [0.2.3-beta.4] - 2026-11-26

### Changed

- Synchronize beta.4 package metadata, README release information, and project documentation.
- Add the beta.4 pre-release checklist and restore the release documentation set.

### Validation notes

- The beta.4 release record reports passing dependency/security audit, build/tests, TypeScript, lint, and package dry run.
- Live Facebook/Messenger interoperability remains a separate authorized runtime check.

## [0.2.3-beta.3] - 2026-11-25

### Added / Changed

- Improve Humanizer command-only detection, command-prefix and alias handling, and admin-only no-prefix commands.
- Improve automatic seen/read receipts and per-thread queue/cooldown behavior.
- Synchronize beta.3 package metadata and release documentation.

---

## [0.2.3-beta.2] - 2026-11-25

### Fixed

- Keep the realtime middleware callback live when Humanizer middleware is installed after `listenMqtt()` starts.
- Add regression coverage proving late-installed middleware processes incoming MQTT events.

### Validation notes

- Build, full test suite, TypeScript check, lint, security/dependency audit, and package dry-run passed in GitHub Actions.
- Authorized live Facebook/Messenger interoperability still requires runtime testing with a real session.

---

## [0.2.3-beta.1] - 2026-11-25

### Added / Changed

- Add smart per-thread outgoing action cooldown and FIFO scheduling.
- Improve humanizer scheduling and typing-indicator cleanup.
- Strengthen session-cookie input validation and login error handling.
- Improve automatic delivery/read receipt compatibility.
- Stabilize MQTT reconnect and typing-indicator lifecycle handling.
- Restore reaction alias parity across flat and namespaced client APIs.

### Validation notes

- CI build, tests, TypeScript, lint, security/dependency audit, and package dry-run passed on the release candidate commit.
- This is a beta candidate for user testing; authorized live Facebook/Messenger interoperability has not yet been verified.
- Native Messenger E2EE capabilities remain outside this beta's verified scope.

---

## [0.2.2] - 2026-11-23

### Changed

- Increment package version for republishing after the previous npm package was unpublished.
- No new feature changes are included relative to v0.2.1.

### Validation notes

- Re-run CI and package dry-run before publishing.
- Authorized live Facebook account interoperability remains unverified; native Messenger E2EE remains unimplemented.

---

## [0.2.1] - 2026-11-23

### Added

- Smart adaptive safety handling for Facebook 429 rate limits and temporary network failures.
- Opt-in in-flight duplicate-send protection through `idempotencyKey`.
- Facebook checkpoint/challenge detection, outgoing-action pause, and explicit verified recovery API.
- Typed `checkpoint` and `safety_resumed` events with backward-compatible exports.

### Changed

- Preserve existing login signatures, callback/event flow, and default message-send behavior.
- Document adaptive safety behavior and checkpoint recovery.

### Validation notes

- Automated CI passed build/tests, TypeScript, lint, dependency audit, and package dry run.
- Authorized live Facebook account interoperability has not been verified; native Messenger E2EE remains unimplemented.

---

## [4.0.2] - 2026-04-11

### Changed

- **Startup log:** Removed the `@dongdev/fca-unofficial v…` banner line on login. **`logger.showBanner()`** is now a no-op (call sites unchanged).
- Dropped the **`boxen`** dependency (it was only used for the old framed banner).

---

## [4.0.1] - 2026-04-11

### Fixed

- **CommonJS default export:** `require("@dongdev/fca-unofficial")` is now the callable **`login`** function (via `dist/cjs.cjs` and `exports.require`), fixing `TypeError: login is not a function` in Mirai-style bots.

### Added

- **`login(credentials, callback)`** and **`login(credentials, options, callback)`** — classic FCA callback shape; the callback receives **`api`** (flat legacy API), not `FcaContext`.
- **`loginAsync(credentials, options?)`** — explicit `Promise<FcaContext>` when you do not want callback overloads.
- **`scripts/cjs-bridge.cjs`** — runs after `tsup` to generate `dist/cjs.cjs`.
- Test: CJS entry is a function and exposes `login` / `createMessengerBot` on the same export.

### Changed

- **`package.json`:** `main` and `exports.require` point to **`dist/cjs.cjs`**; ESM default remains `dist/index.mjs`.
- **README** and **docs/DOCS.md** — document classic `require`, callback `(err, api)`, and build artifacts.

---

## [4.0.0] - 2026-04-11

### Breaking changes

- **License:** The package is now distributed under the **Apache License 2.0** instead of MIT. Review [LICENSE](./LICENSE) before upgrading if your compliance or redistribution policy depends on the previous license.

### Documentation

- Rewrote **README.md**, **DOCS.md**, and **docs/ARCHITECTURE.md** in English with full coverage of the public API: `createMessengerBot`, MQTT realtime, thread cache, namespaced client facade, composer middleware, events reference, and configuration.
- Added API reference tables for all domains: messages, threads, users, account, HTTP, scheduler.

---

## [3.0.29] - 2026-02-22

- Maintenance release (hotfix / version bump).

## [3.0.30] - 2026-02-26

- **Security & supply chain**
  - Removed legacy/self-dependency and old HTTP stack (`request`, `sqlite3`, `npmlog`), pinned `axios` to a secure version, and cleaned up `npm audit` findings (no Critical/High CVEs in runtime deps).
  - Added `SECURITY.md`, restricted the published files via `package.json.files` (no Horizon refs, no bundled node_modules) and wired `npm publish --provenance` into CI for verifiable builds.
- **Event-driven core**
  - Promoted the `api` object to an `EventEmitter` with lifecycle events: `sessionExpired`, `autoLoginSuccess`, `autoLoginFailed`, `checkpoint`/`checkpoint_282`/`checkpoint_956`, `loginBlocked`, `rateLimit`, `networkError`.
  - Hooked these into `loginParser` and the HTTP layer so consumers can react to login, checkpoint, and network conditions without brittle error-string matching.
- **Thread/User info & DB-backed anti-get-info**
  - Refactored `getThreadInfo` and `getUserInfo` to use GraphQL batch calls with optional SQLite caching (via Sequelize models), reducing repeated Facebook requests and aligning with Horizon-style anti-get-info behavior.
  - Added configuration toggles in `fca-config.json` (`antiGetInfo.AntiGetThreadInfo`, `antiGetInfo.AntiGetUserInfo`) to switch between DB-backed and legacy behaviors when needed.
- **Remote control & analytics**
  - Introduced a lightweight WebSocket **remote control client** (`src/remote/remoteClient.js`) driven by `remoteControl` config, emitting `remoteConnected`, `remoteDisconnected`, `remoteStop`, `remoteBroadcast`, and `remoteMessage` events for integration with external dashboards.
  - Taught the MQTT layer to update per-thread statistics in SQLite via an atomic `Thread.increment("messageCount")` on each message, enabling future analytics (e.g. “most active threads”) without impacting message latency.
- **Docs & utilities**
  - Updated `README.md`, `DOCS.md`, and `docs/ARCHITECTURE.md` to document the new event system, DB caching behavior, remote control, proxy configuration, and the optional `broadcast` helper.

## [3.0.28] - 2026-02-22

- Maintenance release (hotfix / version bump).

## [3.0.27] - 2026-02-22

- Maintenance release (hotfix / version bump).

## [3.0.25] - 2026-02-05

- Maintenance release (hotfix / version bump).

## [3.0.23] - 2026-01-30

- Maintenance release (hotfix / version bump).

## [3.0.22] - 2026-01-07

- Maintenance release (hotfix / version bump).

## [3.0.21] - 2025-12-31

- Maintenance release (hotfix / version bump).

## [3.0.20] - 2025-12-31

- Maintenance release (hotfix / version bump).

## [3.0.19] - 2025-12-31

- Maintenance release (hotfix / version bump).

## [3.0.17] - 2025-12-16

- Maintenance release (hotfix / version bump).

## [3.0.15] - 2025-12-12

- Maintenance release (hotfix / version bump).

## [3.0.12] - 2025-12-05

- Maintenance release (hotfix / version bump).

## [3.0.11] - 2025-12-05

- Maintenance release (hotfix / version bump).

## [3.0.10] - 2025-12-05

- Maintenance release (hotfix / version bump).

## [3.0.9] - 2025-12-05

- Maintenance release (hotfix / version bump).

## [3.0.8] - 2025-11-27

- Maintenance release (hotfix / version bump).

## [3.0.7] - 2025-11-27

- Maintenance release (hotfix / version bump).

## [3.0.6] - 2025-11-27

- Maintenance release (hotfix / version bump).

## [3.0.5] - 2025-11-27

- Maintenance release (hotfix / version bump).

## [3.0.4] - 2025-11-27

- Maintenance release (hotfix / version bump).

## [3.0.3] - 2025-11-27

- Maintenance release (hotfix / version bump).

## [3.0.2] - 2025-11-27

- Maintenance release (hotfix / version bump).

## [2.0.32] - 2025-10-30

- Maintenance release (hotfix / version bump).

## [2.0.31] - 2025-10-27

- Maintenance release (hotfix / version bump).

## [2.0.30] - 2025-10-19

- Maintenance release (hotfix / version bump).

## [2.0.29] - 2025-10-19

- Maintenance release (hotfix / version bump).

## [2.0.28] - 2025-10-18

- Maintenance release (hotfix / version bump).

## [2.0.27] - 2025-10-18

- Maintenance release (hotfix / version bump).

## [2.0.26] - 2025-10-16

- Maintenance release (hotfix / version bump).

## [2.0.25] - 2025-10-12

- Maintenance release (hotfix / version bump).

## [2.0.24] - 2025-10-11

- Maintenance release (hotfix / version bump).

## [2.0.23] - 2025-10-11

- Maintenance release (hotfix / version bump).

## [2.0.22] - 2025-10-09

- Maintenance release (hotfix / version bump).

## [2.0.21] - 2025-10-08

- Maintenance release (hotfix / version bump).

## [2.0.20] - 2025-10-08

- **Added:** Config option to enable/disable `autoLogin`.
- **Added:** Auto-update feature (configurable).

## [2.0.19] - 2025-10-07

- Maintenance release (hotfix / version bump).

## [2.0.18] - 2025-10-07

- Maintenance release (hotfix / version bump).

## [2.0.17] - 2025-10-07

- Maintenance release (hotfix / version bump).

## [2.0.16] - 2025-10-07

- Maintenance release (hotfix / version bump).

## [2.0.15] - 2025-10-07

- Maintenance release (hotfix / version bump).

## [2.0.14] - 2025-10-07

- Maintenance release (hotfix / version bump).

## [2.0.13] - 2025-10-07

- Maintenance release (hotfix / version bump).

## [2.0.12] - 2025-10-07

- Maintenance release (hotfix / version bump).

## [2.0.11] - 2025-10-07

- Maintenance release (hotfix / version bump).

## [2.0.10] - 2025-10-07

- Maintenance release (hotfix / version bump).

## [2.0.9] - 2025-10-07

- Maintenance release (hotfix / version bump).

## [2.0.8] - 2025-10-07

- Maintenance release (hotfix / version bump).

## [2.0.7] - 2025-10-06

- Maintenance release (hotfix / version bump).

## [2.0.6-beta] - 2025-10-06

- Beta release (hotfix / version bump).

## [2.0.5] - 2025-10-06

- **Added:** Toggle for `autoLogin` in config.
- **Added:** Auto-update feature.

## [2.0.4] - 2025-10-05

- Maintenance release (hotfix / version bump).

## [2.0.3] - 2025-10-05

- Maintenance release (hotfix / version bump).

## [2.0.2] - 2025-10-05

- Maintenance release (hotfix / version bump).

## [2.0.1] - 2025-10-05

- Maintenance release (hotfix / version bump).

## [2.0.0] - 2025-10-05

- Major version bump (hotfix / version bump).

## [1.0.19] - 2025-05-23

- Maintenance release (hotfix / version bump).

## [1.0.18] - 2025-05-22

- Maintenance release (hotfix / version bump).

## [1.0.17] - 2025-05-07

- Maintenance release (hotfix / version bump).

## [1.0.16] - 2025-05-07

- Maintenance release (hotfix / version bump).

## [1.0.15] - 2025-05-03

- Maintenance release (hotfix / version bump).

## [1.0.14] - 2025-04-28

- Maintenance release (hotfix / version bump).

## [1.0.13] - 2025-04-28

- Maintenance release (hotfix / version bump).

## [1.0.12] - 2025-04-28

- Maintenance release (hotfix / version bump).

## [1.0.11] - 2025-04-24

- Maintenance release (hotfix / version bump).

## [1.0.10] - 2025-04-24

- Maintenance release (hotfix / version bump).

---

[4.0.2]: https://github.com/dongp06/fca-unofficial/compare/v4.0.1...v4.0.2
[4.0.1]: https://github.com/dongp06/fca-unofficial/compare/v4.0.0...v4.0.1
[4.0.0]: https://github.com/dongp06/fca-unofficial/compare/v3.0.31...v4.0.0
[3.0.29]: https://github.com/Donix-VN/fca-unofficial/compare/v3.0.28...v3.0.29
[3.0.28]: https://github.com/Donix-VN/fca-unofficial/compare/v3.0.27...v3.0.28
[3.0.27]: https://github.com/Donix-VN/fca-unofficial/compare/v3.0.25...v3.0.27
[1.0.10]: https://github.com/Donix-VN/fca-unofficial/releases/tag/v1.0.10

## v3.0.30 - 2026-03-07
- Hotfix / auto bump

## v3.0.31 - 2026-03-07
- Hotfix / auto bump


## 0.2.4-beta.1 — Inbox E2EE routing fix

- Resolve the Signal runtime module from the installed OmegA-FCA package location.
- Route legacy FCA `sendMessage` calls for threads received through native E2EE Inbox to Messenger's encrypted direct-text transport.
- Keep ordinary conversations on the existing MQTT send path and refuse plaintext fallback for unsupported E2EE payloads.
- Add regression tests for encrypted DM replies and non-E2EE compatibility.
- Live Facebook Inbox acceptance remains pending.
