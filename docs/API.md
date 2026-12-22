# API and compatibility

**Package:** `@nirzon-islam/omega-fca`  
**Branch snapshot:** `0.2.6-beta.4`  
**Runtime:** Node.js >= 20

## Package entry points

The current `package.json` declares:

- CommonJS: `dist/cjs.cjs`
- ESM: `dist/index.mjs`
- Type declarations: `dist/index.d.ts`

The build is generated from `src/index.ts`. Keep runtime exports, package export maps and TypeScript declarations synchronized.

## Public API areas

The implementation is organized around:

- Login helpers, session normalization and validation.
- Classic FCA callback-compatible methods and Promise login.
- Account, user, thread, group and message operations.
- MQTT listener lifecycle, middleware, reconnect handling and receipts.
- Humanizer middleware and outgoing-action scheduling.
- Optional E2EE bootstrap, Signal runtime and Messenger transport services.
- Namespaced client and higher-level bot-facing wrappers.

For an exact method signature, inspect the current exported implementation and `index.d.ts`; this guide intentionally avoids inventing a complete method list.

## Compatibility contract

- Preserve legacy callback signatures and callback argument order.
- Add Promise helpers without silently changing callback behavior.
- Keep CommonJS and ESM entry points callable as declared in `package.json`.
- Keep `index.d.ts` aligned with runtime exports.
- Do not turn optional E2EE initialization failures into ordinary FCA login failures.
- Do not silently send an E2EE message as plaintext after an encrypted transport failure.
- Treat checkpoint/authentication rejection as a stop condition, not as a transient retry.
- Keep bot-specific command policy outside the generic FCA layer unless it is explicitly part of the public API.

The package's source and tests define the supported contract. Private Facebook endpoints can change independently; source-level support is not a promise of live endpoint acceptance.

## E2EE boundary

E2EE is optional. Its local Signal engine, Messenger Noise connection, device directory, encrypted messaging and Inbox bridge have separate responsibilities. A successful FCA login does not by itself prove that Messenger E2EE is connected. Likewise, an E2EE connection event does not prove outgoing message acceptance.

Incoming decrypt and outgoing send must be validated independently. Record the exact commit, runtime log evidence and test result when reporting either as working.

## Validation

Run the scripts defined in `package.json`:

```bash
npm ci
npm test
npm run lint
npm run typecheck
npm run build
npm pack --dry-run
```

Inspect CI for the exact commit and both configured Node.js versions. A successful local or CI run does not replace authorized live integration testing.
