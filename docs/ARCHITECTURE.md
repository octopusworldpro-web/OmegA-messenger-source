# Architecture

**Package:** `@nirzon-islam/omega-fca@0.2.6-beta.4`  
**Working branch:** `investigation/autoseen/logout`

## Runtime path

1. `src/index.ts` exposes the package entry points.
2. `src/core/auth.ts`, `src/core/auth-helpers.ts` and `src/utils/loginParser/` normalize and validate login input.
3. `src/core/login-helper.impl.ts` assembles the authenticated context, API facade, legacy methods and realtime integration.
4. `src/app/attach-legacy-api.ts` attaches FCA-style methods to the API object.
5. `src/domains/` contains account, message, thread, user, realtime and E2EE operations.
6. `src/transport/http/` and `src/transport/realtime/` contain HTTP/GraphQL and MQTT transport code.
7. `src/compat/` provides callback/Promise compatibility helpers.
8. `src/session/` and `src/core/session-guard.ts` contain session persistence and guard support.

## Realtime and Humanizer

The realtime listener owns MQTT lifecycle, reconnect behavior, checkpoint detection and middleware dispatch. Humanizer is middleware, not an automatic behavior that activates simply because the package is installed. Its source defaults and caller-supplied options are described in [HUMANIZER-CONFIG.md](HUMANIZER-CONFIG.md).

Keep connection recovery separate from authentication rejection. A transient network or sequence-bootstrap failure may be retried according to the listener policy; a definitive checkpoint or authentication rejection must stop outgoing actions and must not be treated as a normal reconnect condition.

## E2EE components

E2EE is opt-in and separate from ordinary FCA login.

- **Bootstrap:** `src/domains/e2ee/bootstrap.ts` resolves `@signalapp/libsignal-client` from the installed FCA package context, creates account-scoped storage beneath the configured data directory, and loads persistent identity metadata.
- **Signal runtime and storage:** runtime/key-store modules manage local Signal identity, prekeys and encrypted state. Keep account storage isolated and protected.
- **Messenger transport:** Noise socket and binary-protocol modules provide the Messenger transport layer.
- **Peer/device directory:** device discovery and per-device addressing support direct encrypted delivery.
- **Messaging:** `messenger-e2ee-service.ts` handles encrypted direct/group message processing, acknowledgements, retry receipts and inbound event dispatch.
- **Inbox bridge:** decrypted messages are delivered through the FCA listener callback path; messages received before a consumer attaches are queued and flushed later.
- **Media:** dedicated modules handle encrypted media payload construction and transport integration.

The exact integration behavior must be checked in current source and tests. Do not infer server-side registration or prekey publication merely from local key generation.

## Login isolation

E2EE initialization is optional. Its failure must not take down an otherwise successful ordinary FCA login. A missing optional Signal dependency should produce a clear E2EE initialization error, not an unrelated package-resolution workaround or a plaintext downgrade.

## Verification boundaries

- Unit tests establish local contracts and deterministic behavior.
- CI establishes that the exact commit passes the configured automated pipeline.
- Live Messenger connection, incoming decrypt and outgoing send are separate acceptance checks.
- Successful incoming decryption does not prove outgoing send works.
- A Noise WebSocket reconnect does not prove the next encrypted send was accepted; confirm the send acknowledgement or equivalent runtime evidence.

Run `npm test`, `npm run lint`, `npm run typecheck` and inspect CI for the exact commit. See [COMPATIBILITY.md](COMPATIBILITY.md) for the project verification rules.
