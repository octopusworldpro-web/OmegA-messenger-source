# Android E2EE and Messenger Secure Storage

Status: Android integration is wired into the opt-in Menu controls, one-to-one encrypted-chat action, Go Mobile bridge, encrypted text send/receive path, Secure Storage PIN recovery, and encrypted-history loader. The Go AAR and APK build successfully in GitHub Actions. Real-account recovery/interoperability, media transfer/decryption, and end-to-end acceptance tests remain pending. Do not describe the feature as fully Messenger-equivalent until those checks pass.

## Intended architecture

- Android uses a Go Mobile AAR around the Messenger E2EE bridge and Meta's mautrix/meta protocol implementation. The legacy Node N-API Signal addon is intentionally not part of the Android runtime.
- Android reuses the FCA-authenticated Facebook cookie session, so the E2EE bridge bootstraps against `www.facebook.com/messages` rather than the separate `www.messenger.com` origin. This keeps the initial-data account identity aligned with the active FCA session.
- Messenger encrypted threads are identified by Meta thread types ENCRYPTED_OVER_WA_ONE_TO_ONE (15) and ENCRYPTED_OVER_WA_GROUP (16). They must never silently fall back to plaintext sending.
- Secure Storage uses Meta's actual Labyrinth/Vesta flow: backup discovery, OPAQUE PIN recovery, virtual-device enrollment, epoch derivation, and paginated message decryption.
- The PIN is entered only inside OmegA Messenger. It is never stored or logged. The recovery code is used in memory and cleared after enrollment.
- The server's remaining-attempt count is surfaced for incorrect PINs. No automatic PIN retries or brute-force behavior.
- Signal device data and Labyrinth history-device state are encrypted at rest with Android Keystore. Decrypted E2EE messages are excluded from the general plaintext MessageCache.
- Sending remains an explicit user action. No auto-replies, scheduled messages, broadcasts, or automatic outgoing interactions are permitted.
- Facebook checkpoints/challenges stop the flow; no bypass or detection-evasion behavior is allowed.

## Upstream implementations and licences

- m008v/fbchat-v2 bridge package, pinned at commit 273de616799010601d41ec517a1c72059b0e7d90, Apache-2.0. Its licence is included beside the copied bridge source.
- mautrix/meta, pinned at commit fcd011b4fe660b27dc3b0745b7f8d01a2eed8d68, AGPL-3.0. Its pkg/messagix/securehistory package implements the Messenger Secure Storage/Labyrinth recovery and history operations. OmegA Messenger's AGPL-3.0-or-later licence is compatible with this dependency.
- The dependency versions and checksums are recorded in this directory's go.mod and go.sum.

## Verification status and remaining work

1. **Build verified:** Go Mobile AAR and Android ARM64 APK build, signing, alignment, package/version, SDK, and ABI checks pass in GitHub Actions.
2. **Implemented, real account check pending:** The bridge validates that the Messenger cookie account ID matches the active FCA account.
3. **Implemented, device test pending:** Signal device state and Labyrinth history-device state are stored through the Android Keystore-backed AES-GCM vault. PINs and recovery codes are not persisted.
4. **Implemented, real backup test pending:** PIN success, incorrect PIN/remaining-attempt handling, pending enrollment retry, and history-page retrieval are wired into the Android UI.
5. **Text path wired, acceptance test pending:** Direct/group encrypted text send, incoming E2EE events, and reply metadata use the Go bridge. One-to-one conversations can be explicitly marked for E2EE; the first text send creates/uses the encrypted direct thread. Detected encrypted threads do not use the FCA plaintext send path.
6. **Not yet complete:** Encrypted media sending, attachment download/decryption in the Android renderer, creation of new encrypted groups, and full multi-page older-history pagination still need implementation and tests.
7. **Storage safety:** Decrypted E2EE messages are not written to the general plaintext MessageCache. Existing session, cache, and database files are not deleted or replaced by this integration.
8. **Required acceptance:** Test two real Messenger accounts, PIN recovery, wrong-PIN attempt reporting, direct/group send/receive, replies, reconnect, and history restoration before claiming Messenger parity.
