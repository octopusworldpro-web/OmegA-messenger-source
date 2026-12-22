# Authentication and session handling

## Supported session input

The public login surface supports session-based authentication using:

- `appState`: an array of cookie objects.
- `Cookie`: a cookie header string, cookie array or supported key/value object.

The parser and validation logic live in `src/utils/loginParser/`, `src/core/auth.ts` and `src/core/session-validation.ts`. Check those implementations and tests for exact accepted shapes before changing the contract.

## Login sequence

The login helper validates and normalizes the supplied session, obtains the account/session context, creates the API facade, attaches legacy FCA methods and prepares realtime listener compatibility.

Login success means the initial authenticated setup completed. It does not guarantee that MQTT will remain connected or that every private Facebook operation will succeed.

## Session safety

- Never print, commit or document AppState/cookie values.
- Keep account sessions isolated.
- Treat Facebook checkpoint/challenge responses as a hard pause; do not bypass them.
- Do not retry credentials indefinitely after definitive authentication rejection.
- Keep session files outside source control and use restrictive filesystem permissions.
- Do not log passwords, 2FA seeds, API keys or secret environment values.

## Session guard and recovery

The package contains session-guard support in `src/core/session-guard.ts`. Read the implementation and tests for exact options and behavior. Do not describe it as a guaranteed session-renewal mechanism.

Distinguish these conditions:

- **Transient transport failure:** network or service unavailability; reconnect may be appropriate.
- **Checkpoint/challenge:** account-owner action is required; pause outgoing actions.
- **Definitive authentication rejection:** stop retrying the rejected session and require an authorized recovery path.
- **Session snapshot mismatch:** investigate account identity and persistence state; do not assume the session is valid.

## Optional E2EE

E2EE initialization happens separately from ordinary FCA authentication. A missing Signal dependency, invalid E2EE metadata or Messenger transport failure must not silently invalidate a successful normal FCA login. Keep E2EE state isolated per account and never reuse another account's Signal store.

## Credential login

Do not assume email/password and 2FA login parity with another package. Document or enable any credential flow only after independently reviewing the current implementation, remote destinations, consent, secret handling and tests.
