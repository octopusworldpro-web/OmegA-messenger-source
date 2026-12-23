# Android E2EE and Messenger Secure Storage

Status: implementation in progress. The Go engine and Labyrinth adapter are being integrated; the Android UI, Keystore persistence, and real-account interoperability tests are not yet complete. Do not enable E2EE or advertise PIN restore as ready until those checks pass.

## Intended architecture

- Android uses a Go Mobile AAR around the Messenger E2EE bridge and Meta's mautrix/meta protocol implementation. The legacy Node N-API Signal addon is intentionally not part of the Android runtime.
- Messenger encrypted threads are identified by Meta thread types ENCRYPTED_OVER_WA_ONE_TO_ONE (15) and ENCRYPTED_OVER_WA_GROUP (16). They must never silently fall back to plaintext sending.
- Secure Storage uses Meta's actual Labyrinth/Vesta flow: backup discovery, OPAQUE PIN recovery, virtual-device enrollment, epoch derivation, and paginated message decryption.
- The PIN is entered only inside OmegA Messenger. It is never stored or logged. The recovery code is used in memory and cleared after enrollment.
- The server's remaining-attempt count is surfaced for incorrect PINs. No automatic PIN retries or brute-force behavior.
- Signal device data and Labyrinth history-device state must be encrypted at rest with Android Keystore before the feature is enabled.
- Sending remains an explicit user action. No auto-replies, scheduled messages, broadcasts, or automatic outgoing interactions are permitted.
- Facebook checkpoints/challenges stop the flow; no bypass or detection-evasion behavior is allowed.

## Upstream implementations and licences

- m008v/fbchat-v2 bridge package, pinned at commit 273de616799010601d41ec517a1c72059b0e7d90, Apache-2.0. Its licence is included beside the copied bridge source.
- mautrix/meta, pinned at commit fcd011b4fe660b27dc3b0745b7f8d01a2eed8d68, AGPL-3.0. Its pkg/messagix/securehistory package implements the Messenger Secure Storage/Labyrinth recovery and history operations. OmegA Messenger's AGPL-3.0-or-later licence is compatible with this dependency.
- The dependency versions and checksums are recorded in this directory's go.mod and go.sum.

## Verification still required

1. Build the Go Mobile AAR for Android ARM64 in GitHub Actions.
2. Verify the AAR is loaded by the Android app and the authenticated Facebook account ID matches the active FCA session.
3. Verify encrypted device state and history-device state are stored only through Android Keystore encryption.
4. Test PIN success, wrong PIN and remaining-attempt handling, pending enrollment retry, and restore of multiple history pages.
5. Test direct/group E2EE text, replies, media download/decryption, and no-plaintext-fallback behavior on a real test account.
6. Verify old history remains intact and no existing session/cache/database files are deleted.
