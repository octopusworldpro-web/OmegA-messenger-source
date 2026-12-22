# Facebook Session Logout Investigation

**Target branch:** `investigation/autoseen/logout`  
**Next intended package version:** `0.2.5-beta.4`  
**GoatBot reference:** `nirzon-islam/OmegA-Goatbot` branch `fca/e2ee-inbox-fix` (read-only)  
**Investigation status:** In progress  
**Last updated:** 2026-12-13

## Scope and safety boundaries

- All FCA code and investigation-document changes for this issue belong on `investigation/autoseen/logout`.
- GoatBot is a read-only integration reference. Do not modify its repository for this investigation.
- Do not change `main`, unrelated branches, production deployments, or published npm tags as part of this work.
- Never store or print Facebook cookies, AppState, passwords, or secret environment values in this document or logs.
- A source change is not considered complete until its focused tests and required build/type checks have evidence.
- Beta.4 publication and Railway deployment are separate release actions and are not authorized by this investigation step.

## Incident summary

The operator manually authenticates in a browser, exports the session cookies/AppState, submits them through the agent workflow, and the Railway GoatBot instance uses that session through OmegA-FCA. The reported symptom is repeated loss of the Facebook session/bot authentication, often within several minutes.

### Evidence observed

Railway Staging service `vibrant-appreciation` (GoatBot branch `fca/e2ee-inbox-fix`) was inspected. In the captured 2026-12-12 UTC log window:

- Facebook login succeeded at approximately `20:35:53 UTC`.
- MQTT transport repeatedly reported `Server unavailable` and attempted reconnects.
- Approximately one hour after login, the scheduled MQTT force-cycle began.
- Shortly after that cycle, the sequence-ID request reported `login_blocked` / `auth_error`.
- Session Guard subsequently reported that the current session snapshot did not match the active account identity.

This sequence is a strong correlation between an unhealthy MQTT connection, the periodic listener cycle, and the later authentication rejection. It does **not** prove that the cycle itself invalidated Facebook's session. Facebook-side security enforcement, cookie expiry/revocation, or another request failure remain possible until additional live evidence is collected.

### Source findings

- FCA's realtime listener defaults to a 60-minute MQTT cycle (`CYCLE_MS_DEFAULT`).
- Before this step, `forceCycle()` only skipped when another lifecycle transition was already active. It did not require the MQTT socket to be connected or the initial `/t_ms` sync to have completed.
- MQTT reconnect attempts, sequence-ID retries, in-flight sequence requests, and the initial sync timeout are tracked separately in listener context.
- The GoatBot config has no explicit `cycleMs` override, so FCA's default applies.
- GoatBot's configured AppState refresh interval is 24 hours, but its email/password fields are empty. That setting cannot independently refresh a manually supplied browser session in this configuration.
- The missing `OMEGA_FCA_SESSION_BACKUP_KEY` warning means encrypted backup was skipped. This is a recovery limitation, not proof of Facebook session invalidation.

## Step-by-step change log

### Step 1 — Prevent unsafe periodic MQTT cycles

**Status:** Source and regression test changes committed; CI was adjusted to run build/test/typecheck before the existing security audit. New validation run pending.

**Problem addressed:** A periodic force-cycle could run while MQTT was disconnected, reconnecting, waiting for initial sync, or retrying sequence-ID retrieval. That could unnecessarily tear down the listener and immediately start a new sequence-ID request while transport/session state was already unhealthy.

**Changes:**

1. Added `MqttCycleReadiness` and `isMqttCycleSafe()` to `src/domains/realtime/reconnect-policy.ts`.
2. Updated `src/domains/realtime/listener.ts` so a periodic cycle is deferred unless:
   - the MQTT client is connected;
   - no reconnect timer is pending;
   - no sequence-ID retry or request is in flight;
   - initial MQTT sync is not pending;
   - reconnect-attempt count is zero; and
   - the listener is not stopping, ending, or already cycling.
3. Exported the readiness helper and its type from `src/index.ts`.
4. Added regression cases to `test/reconnect-recovery.test.cjs` for a healthy connection and each unsafe state.
5. Reordered `.github/workflows/ci.yml` so build, tests, typecheck, lint, and package dry-run execute before the dependency audit. The audit remains a required failing gate; this only prevents audit findings from hiding test results.

**Intended behavior:** If the cycle timer fires while the connection is unhealthy or not fully synchronized, it logs a deferred-cycle warning and leaves the existing reconnect/recovery path in control. It does not force-close the socket or reset sequence state.

**Files changed:**

- `src/domains/realtime/reconnect-policy.ts`
- `src/domains/realtime/listener.ts`
- `src/index.ts`
- `test/reconnect-recovery.test.cjs`
- `.github/workflows/ci.yml`

**Validation evidence:** Initial GitHub Actions run `49056725598` on Node.js 20 and 22 failed at `npm audit --audit-level=high` before build/test. Node.js 22 reported 16 dependency advisories, including critical `cross-spawn` and high `tar`; build, tests, typecheck, lint, and package dry-run were skipped. CI was reordered in commit `1f0afa1` to expose these validation results while retaining the required audit gate. The follow-up CI run is pending. Step 1 remains incomplete until the focused regression test, build, and typecheck have passing evidence. Do not apply `npm audit fix --force`: the audit output proposes breaking dependency downgrades (including Cheerio/MQTT/Sequelize).

**Commits:**

- `bc090d3` — add MQTT cycle readiness policy
- `5af415b` — defer auto-cycle during reconnect or sync
- `b67a7ea` — export readiness policy
- `252f254` — add unsafe-cycle regression cases
- `1f0afa1` — run validation before the dependency audit

### Step 2 — Separate definitive authentication rejection from retryable failures

**Status:** Source and regression tests committed and validated on Node.js 20 and 22. Live Facebook/Railway acceptance remains pending.

**Problem addressed:** The sequence-ID bootstrap path treated any non-array GraphQL response as `Not logged in`. It also classified `no sync_sequence_id found` as an authentication failure, and its final catch path emitted `account_inactive` for generic failures. A malformed response, changed GraphQL payload, or transient request failure could therefore be escalated into a false session-logout event.

**Changes:**

1. Added `isDefinitiveFacebookAuthError()` to `src/domains/realtime/reconnect-policy.ts`. It recognizes explicit login rejection markers and HTTP 401/403; it does not classify network errors, generic unexpected payloads, or a missing sequence ID as proof of logout.
2. Updated `src/transport/realtime/get-seq-id.ts` so unexpected non-array responses become protocol errors unless their error details explicitly indicate authentication rejection.
3. Removed `no sync_sequence_id found` from the authentication classifier.
4. Generic transport/protocol failures are rethrown to the listener's existing exponential reconnect policy instead of emitting `account_inactive`.
5. Exported the classifier and added regression assertions for definitive auth errors and retryable failures.

**Files changed:**

- `src/domains/realtime/reconnect-policy.ts`
- `src/transport/realtime/get-seq-id.ts`
- `src/index.ts`
- `test/reconnect-recovery.test.cjs`

**Intended behavior:** Only explicit authentication rejection is eligible for auth recovery and account-inactive signaling. Generic request/protocol errors remain in the reconnect path.

**Validation evidence:** GitHub Actions run `49056977541` on the preceding Step 2 commit passed build/full tests, TypeScript check, lint, and package dry-run on both Node.js 20 and 22. The required dependency audit failed on both versions due existing dependency advisories (16 reported in the captured audit output, including critical `cross-spawn` and high `tar`). The normalized `login_blocked` / `account_inactive` matcher and its three extra regression assertions were added after that run; final-tip rerun is pending. Do not mark Step 2 complete until the rerun passes all code checks.

**Commits:**

- `1d86c88` — add explicit Facebook auth classifier
- `43114ae` — correct classifier regex
- `0d775cf` — keep transient sequence errors in reconnect policy
- `a7395b4` — export auth classifier
- `bcf8754` — add auth classification regression cases
- `ba78ea7` — emit remaining definitive auth failures after recovery
- `6c11575` — recognize normalized auth rejection reason strings
- `9587ae8` — test normalized auth rejection event names

### Step 3 — Stop stale session persistence after definitive auth rejection

**Status:** Source and regression test committed; validation pending.

**Problem addressed:** The FCA auth emitter stopped MQTT and reconnect timers, but did not stop the optional sequence-ID retry timer or the integration's session snapshot guard. A confirmed authentication rejection should stop stale background work before notifying the consumer.

**Changes:**

1. Updated `src/domains/realtime/emit-auth.ts` to call the optional `api.stopSessionGuard()` when a definitive auth rejection is emitted.
2. Cleared `_getSeqRetryTimer` and reset `_getSeqRetryAttempts` during auth cleanup.
3. Kept the session guard hook optional for classic FCA integrations and guarded it so a cleanup exception cannot suppress the auth event.
4. Added a regression test that verifies the guard stop hook runs, the sequence retry timer is cleared, retry attempts reset, and the API emits `account_inactive`.

**Files changed:**

- `src/domains/realtime/emit-auth.ts`
- `src/index.ts`
- `test/reconnect-recovery.test.cjs`

**Intended behavior:** Once the library has confirmed an authentication rejection, no stale AppState snapshot timer or pending sequence retry should continue running for that rejected API instance.

**Validation evidence:** Pending a fresh Node.js 20/22 CI run. The prior run `49057099364` passed build/full tests, typecheck, lint, and package dry-run on both versions for Steps 1–2; the dependency audit remained failed as recorded above.

**Commits:**

- `60b499b` — stop the session guard and clear sequence retries on auth rejection
- `fe2ffe8` — expose auth cleanup factory for focused testing
- `7f779c9` — test auth cleanup and stale guard shutdown

### Step 4 — Use one authentication classifier across MQTT and HTTP paths

**Status:** Source and regression tests committed; validation pending.

**Problem addressed:** The sequence-ID path, MQTT socket error handler, and guarded HTTP request path previously used different regular expressions and could interpret the same Facebook rejection differently. Some normalized reasons such as `login_blocked` or `account_inactive` could be missed by one path.

**Changes:**

1. Added `getFacebookAuthFailureReason()` beside the shared definitive-auth classifier.
2. Updated `src/transport/realtime/connect-mqtt.ts` to use the shared classifier and reason mapping.
3. Updated `src/domains/realtime/listener.ts` guarded HTTP request handling to use the same classifier.
4. Updated `src/transport/realtime/get-seq-id.ts` to use the shared reason mapping after bounded auth recovery attempts.
5. Exported the reason helper/type and added tests for `login_blocked`, `account_inactive`, `not_logged_in`, and generic 403 reason mapping.

**Files changed:**

- `src/domains/realtime/reconnect-policy.ts`
- `src/transport/realtime/connect-mqtt.ts`
- `src/domains/realtime/listener.ts`
- `src/transport/realtime/get-seq-id.ts`
- `src/index.ts`
- `test/reconnect-recovery.test.cjs`

**Intended behavior:** The same Facebook response is classified consistently regardless of whether it arrives through MQTT, sequence-ID bootstrap, or a guarded HTTP request. Transport failures remain reconnectable and do not become `account_inactive` events.

**Validation evidence:** Pending the next Node.js 20/22 CI run. The previous run `49057099364` passed build/full tests, typecheck, lint, and package dry-run on both versions for Steps 1–2; its dependency audit failed on existing advisories.

**Commits:**

- `0d4d736` — centralize auth failure reason mapping
- `0cb4720` — correct normalized auth reason matchers
- `0dd0619` — use shared classifier for MQTT errors
- `4219c34` — use shared classifier for guarded HTTP errors
- `61a0336` — use shared auth reason mapping in sequence bootstrap
- `efc8dfe` — export shared auth reason helper
- `ae360ac` — test normalized auth reason mapping

### Step 5 — Add a sequence-bootstrap transport regression test

**Status:** Source and regression test committed; validation pending.

**Problem addressed:** The classifier unit tests verified message recognition, but did not exercise the actual sequence-ID bootstrap catch path. A network failure must be rethrown to the listener reconnect policy and must not emit an authentication/logout event.

**Changes:**

1. Exported the sequence bootstrap factory for focused testing.
2. Added a regression test that injects a rejected HTTP request (`socket hang up`) into `createGetSeqID()`.
3. Asserted that the transient request error propagates and the auth-event callback is not called.

**Files changed:**

- `src/transport/realtime/get-seq-id.ts`
- `src/index.ts`
- `test/reconnect-recovery.test.cjs`

**Intended behavior:** Network failures from the sequence bootstrap remain retryable and cannot directly trigger `account_inactive`.

**Validation evidence:** Pending the next Node.js 20/22 CI run. Steps 1–2 previously passed build/full tests, typecheck, lint, and package dry-run on both versions; Step 3–5 require fresh validation.

**Commits:**

- `d1f445b` — export sequence bootstrap factory
- `780f4b7` — expose factory for tests
- `05bad09` — test transient sequence request failures

## Remaining investigation and implementation work

1. Run the focused regression test, full test suite, build, and typecheck on supported Node.js versions.
2. Inspect and test authentication-error classification. A transient transport failure must not be promoted to a definitive Facebook authentication rejection without reliable evidence.
3. Inspect the complete candidate-login recovery path and its handling of transient MQTT errors.
4. Verify Session Guard start/stop ownership across successful login, failed candidate login, account replacement, and definitive auth rejection.
5. Verify the live package version actually installed by GoatBot at runtime without exposing secrets.
6. Verify encrypted session backup configuration and persistent storage requirements.
7. Run authorized Staging acceptance and a soak test covering at least one full automatic-cycle interval.
8. Prepare `0.2.5-beta.4` release notes and tarball verification only after tests pass and release approval is confirmed.

## Acceptance criteria

- Periodic MQTT cycling never tears down a disconnected or reconnecting listener.
- Periodic cycling waits until initial MQTT sync is complete.
- Transient transport failures do not create false authentication-invalid states.
- Confirmed authentication failures are surfaced accurately and stop stale session-saving activity.
- Session replacement remains atomic and account-bound.
- Build, typecheck, full tests, and supported Node.js checks pass.
- Authorized live login and sustained MQTT operation are observed in Staging.
- No secrets or cookie material appear in source, documentation, or logs.

## Current release status

No npm package has been published. No beta dist-tag has been changed. No Railway deployment has been triggered. The work remains confined to the FCA investigation branch.


### CI audit remediation — safe lockfile update

**Status:** One-time GitHub Actions remediation workflow added; execution and resulting audit/CI validation pending.

The latest workflow run `49057533016` confirms that Node.js 20 and 22 both pass build/full tests, TypeScript, lint, and package dry-run. Both jobs fail only at `npm audit --audit-level=high` with 16 findings (1 low, 13 moderate, 1 high, 1 critical). The critical finding is `cross-spawn` 7.0.6 (fixed in 7.1.0+); the high findings include vulnerable `tar` releases.

Added `.github/workflows/audit-remediation.yml`, scoped to pushes of that workflow file on this investigation branch. It runs `npm audit fix --package-lock-only --ignore-scripts`, commits only `package-lock.json` when a semver-compatible update is available, then rechecks the high/critical audit gate. It does not use `--force`, change direct dependency declarations, publish a package, or deploy a service. The normal CI workflow will validate any resulting lockfile commit. If no safe lockfile update is available or the audit remains red, the workflow fails and the unresolved findings remain a release blocker.

**Do not mark the audit resolved until both the remediation workflow and the subsequent Node.js 20/22 CI runs pass.**


#### Follow-up — semver-safe audit fix was insufficient

The one-time workflow's first run showed that `npm audit fix --package-lock-only` could not clear the remaining high-severity `tar` finding without a major transitive update. It left the committed manifest and lockfile unchanged, so no dependency update was falsely recorded as complete.

The remediation workflow has now been revised to add explicit npm overrides for patched `cross-spawn` (`^7.1.1`) and `tar` (`^8.0.2`), regenerate the lockfile without running install scripts, and commit only `package.json` plus `package-lock.json`. This deliberately changes the transitive `tar` major line used by `node-gyp` and `sqlite3`; therefore the full Node.js 20/22 test matrix and package checks must pass before considering this acceptable. The high/critical audit must also pass. If compatibility fails, revert the override rather than weakening the audit gate.


#### Compatibility refinement — tar patch level

The first override run resolved `tar@8.1.8`, whose published engine requirement is Node.js 22+. Because this project explicitly supports Node.js 20, the remediation workflow was refined to pin `tar@8.0.5` rather than accept the newer 8.1.x line. The next lockfile commit and both Node.js matrix jobs must confirm this compatibility; do not release with a Node 20 engine mismatch.


#### Audit result and compatibility gate

The remediation workflow successfully committed `cross-spawn@7.1.2` and `tar@8.0.5` and its `npm audit --audit-level=high` step passed. The audit now reports 14 remaining findings, all below high severity (1 low, 13 moderate).

**Important unresolved compatibility risk:** `tar@8.0.5` declares Node.js `>=22`, while the package and roadmap still require Node.js 20 support. Tar 8 is also a major API line. Therefore the audit passing does not make this dependency change release-ready. The Node.js 20/22 full CI matrix must verify install, build, tests, and package checks. If Node.js 20 compatibility fails, remove the tar override and keep the high-severity audit as an explicit release blocker until a Node-20-compatible dependency path is found. Do not weaken the audit gate or change the project's Node.js support promise to make CI green.


## Update — 2026-12-14 (Steps 1–4 follow-up)

### Step 1 — Dependency audit remediation and compatibility gate

- The investigation branch manifest now overrides cross-spawn to ^7.1.1 and tar to 8.0.5; the current lockfile resolves cross-spawn@7.1.2 and tar@8.0.5.
- The earlier remediation workflow reported that npm audit --audit-level=high passed, with 14 remaining low/moderate findings (1 low, 13 moderate). This is not a clean audit; the required high/critical gate is the CI threshold.
- **Node.js 20 compatibility is still unverified.** The lockfile shows tar@8.0.5 nested under both node-gyp@12.4.0 and sqlite3@6.0.1, while tar declares Node.js >=22. The project and GoatBot still use Node.js 20. Do not call the dependency remediation complete until the Node.js 20 and 22 install/build/full-test/package jobs pass on the current branch tip.
- The latest verified CI run before this lockfile remediation was 49057533016; it passed build/full tests, typecheck, lint and package dry-run on Node.js 20 and 22, but failed the high/critical audit with 16 findings. A current-tip CI result is still required.

### Step 2 — Shared CookieJar concurrency issue identified

- Source audit found that src/core/login-helper.impl.ts created its requestCore and destructured its CookieJar at module load. Every login attempt therefore used the same module-level CookieJar.
- GoatBot's recovery path intentionally starts a candidate FCA login while the previous listener is still active and only stops/swaps the old listener after the candidate becomes ready. With the module-level jar, the old and candidate API instances could read/write the same cookie state.
- This is a concrete concurrency/isolation defect and is consistent with the Session Guard identity mismatch seen in Railway logs. It is a strong root-cause candidate, but live account evidence is still needed to establish whether it caused the reported Facebook logout.

### Step 3 — Per-login CookieJar isolation fix

**Status:** Source and regression test committed; current-tip CI validation pending.

Changes on investigation/autoseen/logout:

1. Added createCookieJar() in src/utils/request/client.ts.
2. Changed loginHelper() to create a fresh CookieJar for each login attempt rather than reusing the module-level jar.
3. Passed that login-owned jar through AppState import, auto-login recovery, DB hydration, HTTP requests, API facade, MQTT context, E2EE bootstrap and Session Guard setup.
4. Updated the auto-login and DB hydration helpers to receive the owning jar explicitly.
5. Added test/login-session-isolation.test.cjs and included it in the full test command. It verifies that two login jars do not share c_user or xs cookie state.

**Safety:** This change does not change Facebook credentials, AppState contents, or session renewal behavior. It isolates local cookie state between concurrent FCA login instances. No GoatBot source was modified.

### Step 4 — Deployed runtime version and live log confirmation

- Railway Staging environment OmegA-Goatbot / service vibrant-appreciation is live on branch fca/e2ee-inbox-fix, deployment commit 0b4121d5ad5e43448e8be4d5573c2c7083897297, deployed 2026-12-11 08:55 UTC.
- The deployment build log explicitly prints Installed OmegA-FCA: 0.2.5-beta.3. This confirms the actual version in that deployment; it is not a guess based on the mutable npm beta tag.
- GoatBot's Dockerfile installs @nirzon-islam/omega-fca@beta at image build time, without a lockfile pin. The deployed build therefore needs an explicit version check on every deployment.
- The FCA investigation branch's package.json still reports 0.2.4; source inspection on this branch is not byte-for-byte proof of the deployed beta.3 package. Compare the published beta.3 tarball/source to the investigation branch before claiming the new fix is already running in Railway.
- Runtime logs from 2026-12-14 05:36–08:33 UTC contain repeated Session Guard errors every three minutes: Session snapshot account identity does not match the active account. The query returned no login_blocked entries in the same 24-hour window. The logs do not expose cookie values, and none are recorded here.
- The staging environment currently reports no mounted persistent volume. This is a storage/recovery concern to review separately; it is not evidence that Facebook itself revoked the session.
- The agent bridge also logged transient fetch failed errors while polling/reporting status. Those are bridge connectivity errors, not proof of Facebook authentication failure.

**Step 4 status:** Runtime package version is confirmed. Source/tarball equivalence and full causal attribution remain pending.

### Current verification boundary

- Per-login CookieJar fix: committed, regression test added; current-tip CI evidence pending.
- Audit threshold: remediation reported high/critical audit pass; Node.js 20/22 current-tip compatibility still pending.
- Runtime version: confirmed as 0.2.5-beta.3 for the latest inspected Railway deployment.
- Root cause: shared CookieJar concurrency is now a strong source-level candidate; live acceptance is still required.
- No npm package was published and no Railway deployment was triggered.


### Current-tip CI result — 2026-12-14

- GitHub Actions run 49246020339 (run #1659), triggered for the updated investigation branch, completed successfully on Node.js 20 and Node.js 22.
- Both matrix jobs passed dependency installation, build and full test suite (including login-session-isolation.test.cjs), TypeScript check, lint, package dry-run, and npm audit --audit-level=high.
- The audit still reports 14 findings below the configured failure threshold: 1 low and 13 moderate. No high or critical findings were reported in this run. The CI gate is green, but the dependency tree is not vulnerability-free. The remaining findings include css-what/cheerio, esbuild, glob/mqtt, and uuid/sequelize paths; avoid npm audit fix --force because npm reports breaking downgrades.
- Node.js 20 and 22 compatibility for the current branch tip is now supported by this full CI matrix. This is automated compatibility evidence, not a substitute for live Facebook login/MQTT acceptance.
- The login CookieJar isolation regression test is included in the full suite and passed on both Node.js versions.


### Deployed beta.3 source comparison — 2026-12-14

- The repository tag v0.2.5-beta.3 exists and its package.json reports version 0.2.5-beta.3, matching the version printed by the inspected Railway build.
- That tag's src/core/login-helper.impl.ts still creates requestCore and destructures jar at module scope; its src/utils/request/client.ts also exports one module-level CookieJar and has no per-login factory. The same shared-cookie design is therefore present in the tagged beta.3 source that corresponds to the deployed version.
- The investigation branch now replaces that design with a fresh CookieJar per login attempt. This directly removes cross-login cookie sharing in the source path used by loginHelper. The deployed Railway service has not received this fix; no deployment was triggered.
- Railway logs for the inspected 24-hour period show repeated Session Guard snapshot identity mismatch messages, but no matching login_blocked, account_inactive, not_logged_in, or explicit login-success/recovery messages in that same window. This supports the cookie-state mismatch diagnosis but does not prove that Facebook invalidated the session or that the shared jar alone caused the reported 5–10 minute logout.
- The exact published npm tarball was not independently unpacked and byte-compared with the Git tag. The build log and matching Git tag provide strong version/source correspondence, but tarball-level identity remains unverified.


## Beta.4 release preparation — 2026-12-14

- Prepared package metadata for `0.2.5-beta.4` in both `package.json` and the lockfile root package entries.
- Added the Beta.4 release notes to `CHANGELOG.md` and updated README version/status references.
- The candidate includes the per-login CookieJar isolation fix, reconnect/auth classification safeguards, and regression coverage already validated by GitHub Actions run [49246020339](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/49246020339) on Node.js 20 and 22.
- CI passed build, full tests, TypeScript, lint, package dry-run, and the high/critical audit gate. The audit still reports 14 lower-severity findings (1 low, 13 moderate).
- **Publication remains an operator action.** No npm publish or dist-tag mutation was performed. After the user publishes `0.2.5-beta.4`, Staging must be redeployed with an explicit package version check, then authorized live login/MQTT acceptance and a 24-hour soak must be completed.
- Current live acceptance is not claimed: Railway Staging still runs beta.3, and no new-code stability verification has yet occurred.


## Dependency remediation compatibility blocker (2026-12-15)

**Status:** Release-blocking; no beta publication or Railway deployment authorized.

The latest inspected workflow run, `49057533016`, checked commit `97d2b921a199a8d223e3941ee8ac2294d25f1ec8`. Both Node.js 20 and 22 jobs passed build/full tests, TypeScript, lint, and package dry-run; both failed only at `npm audit --audit-level=high`. Its log reported 16 advisories (1 low, 13 moderate, 1 high, 1 critical), including vulnerable `cross-spawn` 7.0.0–7.1.0. This run predates the currently inspected package metadata and must not be presented as validation of the current branch tip.

The current branch package metadata has version `0.2.5-beta.4` and overrides `cross-spawn` to `^7.1.1` and `tar` to `8.0.5`. The current lockfile resolves `cross-spawn@7.1.2`, but resolves `tar@8.0.5` under both `node-gyp` and `sqlite3`. Those tar entries declare Node.js `>=22`. The locked `node-gyp@12.4.0` still depends on the tar 7 API. Upstream node-gyp 13.2.0 upgraded to tar 8, but its supported runtime is Node.js 22.22.2+ / 24.15.0+ / 26+; the documented Node 20 support target therefore cannot be assumed compatible. In addition, tar 8 changes its extraction API and node-gyp requires a corresponding install-path change.

**Required next action:** Do not merge/publish this dependency override as release-ready. Preserve the project's Node.js 20 / 22 compatibility requirement while evaluating a tested node-gyp/sqlite3 migration or a narrowly scoped upstream-compatible patch. Validate a clean-source native SQLite build (not only prebuilt-binary installation) on Node.js 20 and 22, then run the full audit and all CI checks on the current branch head. Do not suppress the high-severity audit gate or use `npm audit fix --force`.

**Release status:** Beta.4 is not approved for publication; no npm publish, tag, GoatBot change, or Railway deployment was performed. Facebook live-login acceptance and the 24-hour staging soak remain outstanding.

## Latest CI and Node 20 engine-warning review — 2026-12-15

**Latest branch-tip run:** GitHub Actions run [49499707819](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/49499707819) (run #1663) tested commit `24610fa8c16dd7da9309903450995d55219c8a7a`. Both Node.js 20 and Node.js 22 jobs completed successfully. Each job passed dependency installation, build/full tests, TypeScript, lint, package dry-run, and `npm audit --audit-level=high`.

**Important qualification:** The Node.js 20 install log explicitly emitted `EBADENGINE` for `tar@8.0.5`, whose declared engine is `>=22`, while the job runtime was Node.js `v20.20.2`. npm treated this as a warning and continued, so the green job proves the test suite happened to pass under this install; it does **not** establish supported or clean Node 20 compatibility for the overridden tar dependency or a clean-source native SQLite build. Do not describe the Node 20 dependency path as fully remediated yet.

The same run's audit gate passed because it is configured at high severity, but npm audit still reported 14 findings (1 low, 13 moderate). The displayed remaining paths include css-what/cheerio, esbuild, glob through mqtt/eslint tooling, and uuid through Sequelize. No high or critical findings were reported by this run. Avoid `npm audit fix --force`; npm proposes breaking downgrades for Cheerio, MQTT, and Sequelize.

**Dependency compatibility conclusion:** The current override makes tar 8 available to the locked node-gyp/sqlite3 dependency tree. Tar 8 declares Node.js >=22; current node-gyp 13.2.0 also does not restore Node 20 support (its published support range is Node.js ^22.22.2, ^24.15.0, or >=26). Tar 7.x is not a safe fallback: current public advisory data lists multiple high-severity issues in the 7.x line. References: [node-gyp changelog](https://github.com/nodejs/node-gyp/blob/main/CHANGELOG.md), [tar security advisories](https://vuln.mlab.sh/package/npm/tar), [tar 8 engine metadata](https://vigia.coredls.cloud/npm/tar).

**Required before calling dependency work complete:** choose and implement a supported dependency strategy that does not silently violate the Node 20 engine contract. Then verify both (a) Node 20 and 22 test/build runs and (b) a clean-source SQLite native compilation path on both runtimes, not just prebuilt-binary installation. If no compatible maintained node-gyp/sqlite3 path exists, evaluate replacing the native SQLite dependency as a separate compatibility project; do not silently drop Node 20 support or suppress the engine warning.

**Current release boundary:** CI run #1663 is green at the configured threshold, but dependency remediation is not complete, 14 low/moderate audit findings remain, and the Node 20 tar engine warning is unresolved. Live Facebook login/MQTT acceptance and the 24-hour staging soak remain pending. No npm publish, tag, GoatBot change, or Railway deployment was performed.


### Added native SQLite source-build verification — 2026-12-15

The CI matrix now includes an explicit `npm_config_build_from_source=true npm rebuild sqlite3 --build-from-source` step immediately after dependency installation. This is intended to exercise the native compilation path rather than relying only on the prebuilt binary path. The change is limited to the investigation branch's CI workflow; it does not change package dependencies or production behavior.

- Workflow change commit: `f19733a932e8744fdff48cfbee4a6972e21bdee4`.
- Validation run: [49504360232](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/49504360232), run #1665.
- At the time of this documentation update, the run was queued; source-build success/failure is not yet known. Do not treat the added step as passed until both Node.js matrix jobs finish and their logs are inspected.


## Native SQLite source-build result and dependency decision — 2026-12-15

The new explicit source-build CI check exposed a real incompatibility; it must not be hidden or treated as a green release check.

- Workflow run [49504402910](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/49504402910), run #1666, tested commit `0dba21782a91e8c7ec32722ba92a05fef0676537`.
- Node.js 20: forced `sqlite3` source rebuild succeeded; full tests, typecheck, lint, package dry-run, and high-severity audit gate also passed.
- Node.js 22: forced source rebuild failed before compilation. The log identifies `node-gyp@12.4.0` calling the removed tar 7 stream API while the override resolves `tar@8.0.5`; exact exception: `TypeError: extract needs input or file` from `node_modules/node-gyp/lib/install.js`. Remaining validation steps were skipped.

**Upstream compatibility evidence:** node-gyp PR [#3396](https://github.com/nodejs/node-gyp/pull/3396) merged the tar 8 API adaptation, and node-gyp 13.2.0 includes it. However, node-gyp 13's supported runtime range is `^22.22.2 || ^24.15.0 || >=26.0.0`; it does not preserve this package's Node.js 20 support. The sqlite3 6.0.1 package declares an optional peer dependency on node-gyp 12.x. Simply forcing node-gyp 13.2.0 is therefore not a verified, compatible fix for this dependency graph. References: [node-gyp PR #3396](https://github.com/nodejs/node-gyp/pull/3396), [node-gyp release notes](https://github.com/nodejs/node-gyp/blob/main/CHANGELOG.md), [sqlite3 package metadata](https://www.npmjs.com/package/sqlite3).

**Decision:** Keep the failing source-build check visible until there is a supported solution. Do not downgrade tar to 7.x: public advisory data shows the 7.5.24 line remains affected by multiple high-severity advisories fixed only in tar 8. Do not raise the package's minimum Node version, override the sqlite3 peer dependency to node-gyp 13, or suppress the failing check without explicit compatibility evidence and an approved product decision.

**Release blocker remains:** A maintained SQLite/native-build dependency path that simultaneously preserves Node.js 20/22 and uses patched archive extraction must be selected and validated. The source-build failure is now reproduced on Node 22 and documented. No npm publish, tag, GoatBot change, or Railway deployment was performed. Facebook live login/MQTT acceptance and the 24-hour staging soak remain outstanding.


## Latest CI result and validation visibility — 2026-12-16

GitHub Actions run [49724960602](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/49724960602), run #1667, tested commit `73a6e2171fcd0252ed3b8c203d302b38ab6cbad0`.

- Node.js 20: SQLite forced source rebuild passed; build/full tests, TypeScript, lint, package dry-run, and `npm audit --audit-level=high` all passed. The audit reports 14 findings (1 low, 13 moderate); no high/critical findings in this job.
- Node.js 22: dependency installation passed, but the forced SQLite source rebuild failed before compilation. The exact failure is `TypeError: extract needs input or file` in `node-gyp@12.4.0` while it invokes the tar 7 stream API against the overridden `tar@8.0.5`. Because this step ran before the remaining checks, Node 22 build/tests/typecheck/lint/package/audit were skipped in this run.
- This run therefore does not establish a green Node 20/22 matrix. It also does not establish that all 14 audit findings are present on Node 22; that audit did not execute in this run.

### Upstream tar 8 compatibility research

- Upstream node-gyp PR [#3396](https://github.com/nodejs/node-gyp/pull/3396) merged the tar 8 extraction API adaptation and an additional stream-completion/checksum safeguard.
- The merged upstream commit inspected for that change identifies itself as node-gyp `13.1.0` and declares Node.js engines `^22.22.2 || ^24.15.0 || >=26.0.0`. It is therefore not a drop-in fix for this package's Node.js 20 support contract.
- Do not simply override node-gyp to 13.x or treat the upstream fix as a Node 20-compatible solution. A reviewed, supported patch/fork or a different dependency strategy is still required before the forced source-build gate can pass on both runtimes.

### CI validation ordering adjustment

The SQLite source-build check has been moved after the regular build/tests, TypeScript, lint, package dry-run, and security audit steps. This does not suppress or weaken the source-build failure: it remains a required failing CI step, but its failure will no longer prevent the independent Node.js 22 validations from running.

- CI ordering change commit: `0c051ea796df45f719829be95c1f469eff5a418e`.
- The next run must independently report all regular checks and the strict SQLite source-build result for both Node.js 20 and 22.
- No npm publish, release tag, GoatBot change, or Railway deployment was performed.
- Beta.4 remains not release-ready. Live Facebook login/MQTT acceptance and the 24-hour staging soak remain outstanding.


## Latest source-build failure confirmation and patch assessment — 2026-12-16

GitHub Actions run [49726876712](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/49726876712), run #1670, confirms the same dependency incompatibility on the current branch tip:

- Node.js 20: all checks passed, including the forced SQLite native source rebuild.
- Node.js 22: build/full tests, TypeScript, lint, package dry-run, and the high-severity npm audit gate all passed. The forced SQLite source rebuild failed at Node header extraction, before native compilation, with `TypeError: extract needs input or file` in `node-gyp@12.4.0`.
- The audit step reports 14 findings (1 low, 13 moderate); the configured high-severity threshold passes. This is not a zero-vulnerability result.
- The package dry-run identifies `@nirzon-islam/omega-fca@0.2.5-beta.4`, but dry-run success is not publication approval or live acceptance evidence.

**Root cause is now narrowed to the node-gyp/tar API boundary, not SQLite C++ compilation:** the lockfile resolves `node-gyp@12.4.0` with `tar@8.0.5`. The failing node-gyp code calls the tar 7 stream interface, while tar 8 requires its `input` option/iterator interface. The error occurs while extracting downloaded Node headers.

**Upstream patch review:** merged node-gyp PR [#3396](https://github.com/nodejs/node-gyp/pull/3396) changes `lib/install.js` to pass `source.iterator({ destroyOnReturn: false })` to `tar.extract({ input })`, then drains the remaining download so the checksum covers the full response. The upstream release containing this change is node-gyp 13.2.0, whose supported Node engine range excludes Node 20. This is therefore a useful implementation reference, not a drop-in version upgrade for this package's declared `node >=20` contract.

**Do not mark this fixed yet:** no backport to node-gyp 12 has been implemented or tested in this repository. The safe next engineering action is to maintain a narrowly scoped, reproducible patch/fork of node-gyp 12 carrying the reviewed upstream extraction change, then prove clean install + forced SQLite source rebuild on Node 20 and Node 22, and verify that the patch is present in the packed package's install path. Do not downgrade tar, raise the Node floor, or suppress this CI gate as a workaround.

**Current pre-publish status:** regular checks pass on both matrix runtimes, but the required native source-build gate fails on Node 22; 14 low/moderate audit findings remain; the tar/node-gyp remediation is not complete. No npm publish, release tag, GoatBot change, or Railway deployment was performed. Live Facebook login/MQTT acceptance and the 24-hour staging soak remain post-publish/deploy validation items, not completed evidence.


## Latest Node 20/22 native-build compatibility work — 2026-12-16

**Status:** CI-only compatibility backport added; validation is pending the resulting GitHub Actions run. This is not yet a passing fix or a release approval.

**Root cause addressed:** The repository's root npm override resolves `node-gyp@12.4.0` against `tar@8.0.5`. Node-gyp 12 uses the tar 7 stream-destination API, while tar 8 requires iterator input. Upgrading to node-gyp 13 is not acceptable because its engine range drops Node 20.

**Implementation:**

1. Added `scripts/patch-node-gyp-tar8.cjs`, a guarded backport of upstream node-gyp PR #3396's stream extraction change onto node-gyp 12.4.0.
2. The script verifies the exact node-gyp/tar versions, requires the expected unmodified source context, refuses unknown layouts, applies the iterator-based extraction and drains the remaining response stream for checksum completion. It is idempotent and validates the resulting source.
3. CI applies this patch after `npm ci` and before the build/test checks; the existing forced SQLite source rebuild remains in the Node 20/22 matrix.
4. No package version, npm publication, Railway deployment, GoatBot source, or Facebook session data was changed.

**Validation still required:** The new CI run must pass the complete Node 20 and Node 22 matrix, including the forced SQLite source rebuild, before this backport can be called verified. The patch is scoped to this repository's CI dependency tree; it does not claim to patch arbitrary downstream applications that independently impose the same node-gyp/tar override.

**Upstream reference:** nodejs/node-gyp PR #3396, merged as `fe7b3382766946215fc2603fe5206496b85bb6df`.


### Backport script layout correction — 2026-12-16

The first CI attempt exposed a dependency-layout difference: Node 20 did not place the optional node-gyp package at the repository root, while the initial patch script assumed that exact path. Node 22 reached and passed the patch step. The script was corrected to discover nested node-gyp 12.4.0 instances, resolve each instance's actual tar dependency, patch only tar 8.0.5, and explicitly accept tar 7 as already compatible. Unknown versions or source layouts still fail closed. The next matrix run is required to verify this correction; no native source-build success is claimed yet.


### Node 20 optional peer layout handling — 2026-12-16

The next CI attempt confirmed that Node 20's npm install omits the project-local optional node-gyp 12.4.0 peer, whereas Node 22 installs it. The guarded script now treats the absence of a project-local node-gyp as a no-op on that matrix leg; the forced `npm rebuild sqlite3 --build-from-source` remains the actual Node 20 compatibility gate. Node 22 still must locate and patch the exact node-gyp 12.4.0 + tar 8.0.5 pair. Validation is pending the next full run.


### CI validation finding — helper lint cleanup — 2026-12-16

The latest matrix run confirmed the backport helper executes on both Node versions and the Node 22 build/full test and TypeScript checks passed. Lint then caught two empty catch blocks in the new helper; both now include explicit comments explaining the intentionally ignored unrelated package manifests. Node 20's build/test leg and the Node 22 source-build gate were still running when this entry was written. A fresh full matrix run is required after this lint-only correction.


The helper's lint follow-up also normalized the nested catch-block indentation and its console newline escapes; no behavioral change was intended. The full matrix must be rerun against this exact head.


## CI matrix green after node-gyp 12 / tar 8 backport — 2026-12-16

**Verified run:** GitHub Actions run #1682, ID `49744093724`, commit `12da29462f1eaea3c8ba1364d79c09454c3830d4`. Overall conclusion: **success**.

Both Node 20 and Node 22 jobs passed every configured step:
- dependency installation;
- guarded compatibility backport step;
- build and full test suite;
- TypeScript check;
- lint;
- npm package dry run;
- `npm audit --audit-level=high`;
- forced SQLite native source rebuild (`npm_config_build_from_source=true npm rebuild sqlite3 --build-from-source`).

**Runtime detail:** Node 22 found and patched one project-local `node-gyp@12.4.0` instance paired with `tar@8.0.5`. Node 20 did not install a project-local node-gyp 12 peer, so the helper safely left npm's bundled node-gyp untouched; the actual forced SQLite source rebuild nevertheless completed successfully. Both jobs reported `rebuilt dependencies successfully`.

**Audit qualification:** The configured high-severity gate passed, but npm reported **14 existing vulnerabilities (1 low, 13 moderate)**. This is not a zero-vulnerability audit and remains visible for dependency follow-up. No `npm audit fix --force` or breaking dependency downgrade was applied.

**Package dry-run:** Both matrix legs successfully dry-ran `@nirzon-islam/omega-fca@0.2.5-beta.4`; 56 files, 625.0 kB packed / 2.8 MB unpacked. This is packaging validation only, not publication or downstream live acceptance.

**Release boundary:** The Node 20/22 CI and SQLite native-source-build blocker are verified resolved on this branch. No npm publish, GitHub release, Railway deploy, or live Facebook login/MQTT acceptance was performed. The latter remains a post-deploy acceptance/soak task and cannot be claimed from CI.


## Dependency audit triage — 2026-12-16

**Evidence:** GitHub Actions run [49744093724](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/49744093724), Node.js 20 and 22 job logs. Both audit steps completed with exit code 0 at the configured `--audit-level=high` threshold. npm still reports 14 findings (1 low, 13 moderate); the audit is not clean.

### Findings and safe-remediation decision

- **esbuild (low):** the lockfile's `0.27.7` is affected by GHSA-g7r4-m6w7-qqqr; upstream marks `0.28.1` as patched. This is a development/build dependency. The lockfile has not yet been regenerated to the patched version, so this finding remains open.
- **css-what / css-select / cheerio (moderate):** npm's suggested automatic fix downgrades Cheerio to `0.22.0`, a breaking change. Do not apply that fix blindly; evaluate a supported Cheerio/select dependency upgrade and test all parsing call sites.
- **glob via help-me / mqtt and eslint's file-entry-cache chain (moderate):** npm's suggested forced fix upgrades MQTT to `5.18.0`, a major transport-library change. Do not apply without an MQTT 4-to-5 compatibility migration and regression coverage. The listener/reconnect behavior is especially sensitive to this change.
- **uuid via Sequelize (moderate):** npm's suggested forced fix downgrades Sequelize to `3.30.0`, a major and incompatible downgrade from the project's Sequelize 6 line. Do not apply. Evaluate a compatible Sequelize 6 dependency update/override only after validating the UUID API used by Sequelize.
- **Remaining low/moderate count:** the audit output reports 14 affected package instances, not 14 independent direct dependencies. A blanket `npm audit fix --force` would introduce the above breaking changes and is explicitly rejected.

### Decision / remaining work

No dependency manifest or lockfile change was made from this audit triage because the remaining moderate paths require major dependency/API decisions and cannot be safely resolved by a blind lockfile rewrite. The known esbuild patch is actionable, but must be applied with a regenerated lockfile and then validated by both Node.js matrix jobs before it can be called fixed.

The Node.js 20/22 CI matrix and forced SQLite source-build check remain green on run #1682. The configured high-severity audit gate passes, but the audit is not zero-findings. **Beta.4 is therefore not described as vulnerability-clean.** Keep the release boundary unchanged: no npm publish, GitHub release/tag, Railway deployment, or GoatBot modification. Live Facebook login/MQTT acceptance and the 24-hour Staging soak still require the separately authorized live environment.

## Beta.4 release preparation — 2026-12-16

- Confirmed package manifest version is `0.2.5-beta.4`; no version bump was made.
- Updated the README version badge to match the package manifest.
- Finalized the beta.4 changelog with the latest verified CI evidence and an explicit live-validation limitation.
- Latest source-validation run before these documentation-only release-preparation edits: [49746107589](https://github.com/octopusworldpro-web/OmegA-FCA-test/actions/runs/49746107589), green on Node.js 20 and 22, including build/full tests, typecheck, lint, package dry-run, high/critical audit gate, and forced SQLite native source build.
- Documentation-only commits are being revalidated by CI; do not treat their validation as complete until the latest branch-tip run is green.
- No npm publish, npm dist-tag change, Git tag/GitHub release, Railway deployment, or GoatBot change was performed.
- Live Facebook login, sustained MQTT operation, and 24-hour soak remain post-deploy acceptance checks and are not claimed as complete.
