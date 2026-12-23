# OmegA Messenger — Cumulative Beta What's New

- **[IMPROVEMENT] Smaller Android APK:** Compress native Android libraries inside the APK to reduce download size without removing app features, changing the UI, or minifying runtime code.
- **[FIX] Encrypted media bridge:** Connect Android's E2EE composer and attachment download action to the existing Signal/Noise media transport for encrypted images, videos, audio/voice, stickers, and documents. Encrypted media never uses the regular FCA upload path.
- **[FIX] Android E2EE media build:** Match gomobile's 64-bit integer parameters for media dimensions and duration so the Android Kotlin module compiles.
- **[FIX] E2EE read receipt build:** Include the Go formatting package used for read-receipt validation so the E2EE bridge tests compile.
- **[FIX] Messenger read receipts:** Send read watermarks through Messenger's local-sync thread task using the newest loaded message timestamp; retain the FCA read path as a fallback when the secure bridge is unavailable.

This file is the running record of user-visible changes made after the latest verified Stable release. It is the source for the next Stable release's What's New notes.

## Release baseline

- Latest verified Stable: **0.1.6**
- Stable tag: [`v0.1.6`](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/v0.1.6)
- Stable APK: [omega-messenger-stable.apk](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/download/v0.1.6/omega-messenger-stable.apk)
- Stable release manifest: [latest-stable.json](https://github.com/nirzon-islam/OmegA-Messenger-Releases/blob/main/latest-stable.json)
- Latest published Beta: [`0.1.7-beta.83`](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/beta-0.1.7-beta.83)
- Latest Beta manifest: [latest-beta.json](https://github.com/nirzon-islam/OmegA-Messenger-Releases/blob/main/latest-beta.json)
- Next Beta sequence: **0.1.7-beta.N**, where N is this repository's Android workflow run number.

## Next Beta release notes

- **[FIX] Facebook message history compatibility:** Update the legacy history query to a newer known Facebook GraphQL document ID and cover the documented `o0.data.message_thread` batch response shape, alongside nested response-envelope regression tests.

- **[IMPROVEMENT] Messenger-style Secure Storage PIN entry:** Replace the plain PIN field with six rounded, individually highlighted digit cells showing entered digits, numeric-only input, six-digit limit, and automatic keyboard focus. Keep the existing Secure Storage verification and recovery flow unchanged.

- **[FIX] Muted conversation notifications:** Respect Messenger mute expiry for direct chats and groups in background push alerts and the in-app Notifications feed. Persist the mute expiry locally after a successful mute action so alerts are suppressed immediately, including when the app moves to the background.
- **[FIX] CI compatibility:** Preserve the established `invalid message_thread response` error contract while retaining the expanded Facebook response-envelope diagnostics.

- **[FIX] Personal inbox recovery:** Detect groups-only Facebook inbox responses, preserve previously cached one-to-one conversations instead of overwriting them, and log safe direct/group thread counts for diagnosis.
- **[FIX] Message history compatibility:** Accept supported Facebook GraphQL message-thread response envelopes using either nodes or edges, and report safe response-key diagnostics when Facebook returns an unsupported shape.
- **[FIX] E2EE readiness:** Wait for the encrypted transport to become connected before reporting success or checking Secure Storage, with a bounded timeout and clear failure reason.
- **[FIX] Messenger E2EE thread recognition:** Recognize Facebook's native encrypted Tincan thread types (7, 8, 13) as well as encrypted-over-WhatsApp types (15, 16), including encrypted groups (8 and 16).
- **[FIX] Automatic E2EE connection:** Start the secure transport after every successful login; remove the global E2EE on/off switch and local per-chat "start encryption" control. Encryption is selected from Facebook's actual thread metadata rather than a local preference.
- **[FIX] Secure Storage PIN reporting:** Distinguish a cryptographically verified PIN from an already-restored device or a pending enrollment, so an unchecked PIN is never reported as accepted. Keep restore state separate for each Facebook account.
- **[FIX] Encrypted history loading:** Route Messenger-encrypted conversations through Secure Storage history and pagination instead of the legacy plaintext GraphQL history endpoint. Expand Facebook message-history response handling for direct arrays and nested batch envelopes.

- **[FIX] Facebook trusted-device persistence:** On app logout, clear only account authentication cookies while preserving Facebook device-recognition cookies and browser storage, so future sign-ins can reuse the remembered device. Backing out of sign-in no longer clears browser cookies.

- **[FIX] Browser logout detector:** Keep a single main-frame navigation listener and correctly recognize Facebook logout/login redirects before synchronizing the app session.

- **[FIX] Browser logout synchronization:** Logging out of Facebook in the in-app browser now invalidates the matching OmegA session and returns to sign-in, while preserving encrypted device keys and history.
- **[FIX] Automatic encrypted messaging recovery:** Enable E2EE by default after sign-in, check Messenger Secure Storage, prompt for the PIN only when a PIN-protected backup needs restoring, and retry an already-started history enrollment.
- **[FIX] Background session recovery:** Retry a failed service session restore when the app moves between foreground/background or its task is removed, without clearing the saved session.
- **[FIX] Runtime startup retry:** Allow retry after storage/bootstrap failures that occur before the embedded Node runtime starts.

- **[FIX] E2EE session refresh:** Use the live FCA cookie jar when handing the authenticated session to Secure Messaging, so rotated Facebook cookies are not replaced by an older login snapshot.

- **[IMPROVEMENT] Browser diagnostics and loading:** Keep the WebView's normal HTTP cache enabled, record page-load duration, and capture main-frame network and HTTP failures in Debug Logs without recording full URLs or query parameters.
- **[FIX] Background error visibility:** Preserve exception details for background session restoration, event polling, notification replies, and cache-update failures in Debug Logs.
