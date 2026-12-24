- **[FIX] FCA history error diagnostics:** Preserve structured Facebook/FCA error codes and messages in Android bridge logs instead of collapsing object errors to `[object Object]`.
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

- **[FIX] Missing encrypted DMs:** Merge encrypted conversations discovered by Messenger local sync into the inbox, including native direct and group thread types.
- **[FIX] E2EE session bootstrap:** Merge same-account Facebook browser cookies into the secure bridge session and validate the required Facebook session cookies before connecting.
- **[FIX] Reply previews:** Keep unresolved reply targets visible, fetch the exact original message when available, and refresh the conversation for FCA reply events.
- **[FIX] Inbox pagination:** Fetch additional conversation pages instead of relying on a single GraphQL thread-list response.

- **[FIX] Android event polling build:** Remove a duplicate local event-type declaration that prevented the Beta APK from compiling; preserve existing event and mute-filter behavior.

- **[FIX] Reply metadata resolution:** Handle FCA Delta `messageReply` / `repliedToMessage`, GraphQL quote metadata, nested message IDs, and outgoing E2EE reply previews.
- **[FIX] E2EE live message retention:** Keep decrypted events for inactive conversations in session memory without writing plaintext E2EE content to the persistent message cache; log transport/decrypt errors without logging message bodies.
- **[FIX] Muted reply notifications:** Apply conversation mute filtering to `message_reply` events and resolve thread IDs from nested Messenger event metadata in foreground and background paths.
- **[FIX] History response parsing:** Traverse deeper Facebook GraphQL batch envelopes and cover the extended nesting depth with a regression test.

- **[UI] Messenger-style message bubbles:** Size text bubbles to their content while preserving the existing 76% screen-width maximum; long messages wrap at that maximum.
- **[FIX] Reply-to-bubble detection:** Resolve Facebook reply-source IDs and Matrix-style in-reply-to event IDs against loaded conversation history, while retaining embedded quoted-message previews.

- **[FIX] Facebook message history response parsing:** Decode JSON-serialized per-query batch payloads before locating `message_thread`, and cover the serialized `o0` envelope with a regression test.

- **[FIX] Facebook message history compatibility:** Restore the previously used GraphQL document ID after Facebook rejected the newer query, and omit the first-page `before` cursor when no timestamp exists.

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

<!-- These entries are the user-visible changes queued for the 0.1.7 Beta line. -->

- **[FEATURE] End-to-end encrypted chats:** Automatically connect the secure transport after login, recognize Facebook's native encrypted direct and group thread types, send and receive encrypted text, and restore older encrypted history through Messenger Secure Storage. The app does not locally force encryption onto unencrypted chats. Encrypted media sending and creation of new encrypted groups remain unavailable.
- **[FIX] Error diagnostics:** Preserve exception stack traces for bridge and E2EE failures, and include user-visible error notifications in Debug Logs. Raw E2EE event payloads and decrypted message content are not logged.
- **[FIX] Incoming reply detection:** Preserve Facebook's nested reply/quote metadata through GraphQL and legacy FCA message formatting so the conversation renderer can identify the original message and show its sender and quoted preview.

- **[FIX] Chat Head positioning:** Preserve each conversation bubble's screen position across service restarts, correct drag direction and edge snapping, and keep each bubble's avatar tied to its conversation.
- **[FIX] Independent Chat Head window:** Open the service-owned expanded overlay directly; switch conversations inside that same window, minimize without removing the bubble, or close the selected bubble.
- **[IMPROVEMENT] Update download diagnostics:** Show DownloadManager state and pause/failure reasons, and record status transitions and stalled-at-zero progress in private on-device diagnostics.
- **[FIX] Stuck update downloads:** Retry a stale paused request with a fresh transfer instead of reopening the same request at zero bytes.
- **[FIX] Hidden download access:** Hiding the progress panel no longer loses the active download; Settings shows Downloading and reopens the existing transfer.
- **[FIX] Download cancellation:** Cancel remains the explicit action to stop and remove the active APK download.
- **[IMPROVEMENT] Session polling:** Remove the extra periodic Facebook thread-list request used only for background session validation while retaining FCA checkpoint and session-invalid handling.
- **[FIX] Inbox loading:** Avoid optional profile lookups that delay the conversation list, allow slower thread requests to complete, and show a retry state instead of a false empty inbox when loading fails.
- **[FIX] Real-time message sync:** Render wrapped incoming message events immediately and coalesce overlapping refreshes so newer messages are fetched after an active refresh completes.
- **[SAFETY] User-controlled Android runtime:** Disable bot-only scheduling, humanizer behavior, saved-credential auto-login and remote control; stop login when Facebook presents a security checkpoint.

### Included in Stable 0.1.5

These changes are already included in the Stable 0.1.5 release notes. They are recorded here only to document the new baseline and must not be duplicated as pending changes.

- Preserved locally cached original unsent-message content—including available text, attachments, reply context, and reactions—when conversation history refreshes.
- Prevented generic unsent/deleted placeholders from replacing previously cached original message content.
- Improved single-conversation Seen receipts by sending them after message history loads, checking confirmation, logging failures, and retrying transient errors while the conversation remains open.
- Enabled Android high-importance background message notifications for Messenger-style heads-up pop-ups, retaining inline Quick Reply.
- Refined app-wide action buttons with graphite monochrome styling in dark mode and blue-accent styling in light mode, plus cleaner spacing, rounded surfaces, subtle borders, and restrained elevation.

## Included in Stable 0.1.6

### Changes delivered during Beta 0.1.6 development

- **[FIX] Resumable update downloads:** Keep the DownloadManager ID while the user hides the progress panel; reopen the existing progress view from Check for Updates, resume tracking after returning to the app, and avoid enqueuing a duplicate for the same APK URL. Cancel remains the explicit action that stops and removes the download.
- **[UI] Conversation long-press menu:** Show a Messenger-style action sheet for a conversation, with Open conversation, Conversation details, Mute notifications, Archive/Unarchive, and Delete actions.
- **[UI] Messenger-style Menu navigation:** Replace the Settings navigation tab and gear icon with a three-line hamburger icon and Menu label; retain the existing settings content inside that Menu screen.
- **[FEATURE] Selected-text formatting:** Add Bold, Italic, Strikethrough, and Monospace actions to the text-selection toolbar. Since the current FCA send-message endpoint accepts plain text and exposes no rich-text formatting metadata, compatible Latin letters/digits are serialized as Unicode styled characters so the receiver sees the styling; Bengali and other unsupported scripts remain unchanged.

- **[FIX] Reply context:** Resolve reply/quote metadata recursively through nested FCA payload containers and look up referenced message IDs in loaded history. Show the original sender and quoted text/attachment preview in both the main conversation and expanded Chat Head overlay.
- **[FEATURE] User-controlled Chat Heads:** Chat Heads stay off by default; users can enable them in Menu and grant Android Display over other apps access. A draggable conversation bubble can be opened from the conversation long-press menu; tapping it opens a service-owned floating overlay with conversation history and user-initiated text sending.
- **[UI] Chat Heads permission guidance:** Replace the Chat Heads checkbox with an ON/OFF switch and show a Bengali step-by-step guide for Android's restricted-settings and Display over other apps permissions before opening system settings.
- **[FEATURE] Shared Messenger Chat Head UI:** A tapped bubble opens the actual MainActivity chat list and conversation screen in a floating window. The message renderer, reply context, attachments, reactions, formatting, composer, and send flow are shared with the in-app experience rather than duplicated in a simplified Chat Head renderer. Users can switch conversations, minimize while keeping the bubble, or close the active bubble.
- **[FIX] Chat Head dismissal:** Add a visible close target while dragging a bubble and dedicated Minimize and Close Chat Head controls in the overlay panel; minimizing keeps its bubble active.
- **[FIX] Notification-triggered Chat Heads:** When Chat Heads are enabled and overlay access is granted, an incoming message adds or updates that conversation's bubble automatically. This bubble trigger works independently of Android notification-posting permission; the normal message notification is still shown only when that permission is granted.

## Maintenance rules

1. After every Beta code update, append its user-visible changes here under a new dated or versioned entry. Do not overwrite earlier Beta entries.
2. Keep the changes concise and user-facing; omit internal implementation details unless they explain a user-visible fix.
3. Include only changes actually committed to the authoritative Android `main` branch. Do not claim an item is built, tested, or released without evidence.
4. Keep all pending entries until a Stable release is published and its `latest-stable.json` manifest is verified.
5. When Stable is published, move the accumulated pending entries into the Stable release notes, update the baseline at the top, and start a fresh pending section for changes after that Stable release.
6. Beta release notes may contain only the changes for that Beta update; this cumulative file must retain the full set of changes waiting for Stable.

## Pending changes for the next Stable release

- **[FEATURE] End-to-end encrypted chats:** Automatically connect the secure transport after login, recognize Facebook's native encrypted direct and group thread types, send and receive encrypted text, and restore older encrypted history through Messenger Secure Storage. The app does not locally force encryption onto unencrypted chats. Encrypted media sending and creation of new encrypted groups remain unavailable.
- **[FIX] Incoming reply detection:** Preserve Facebook's nested reply/quote metadata through GraphQL and legacy FCA message formatting so the conversation renderer can identify the original message and show its sender and quoted preview.
- **[FIX] Chat Head positioning:** Preserve each conversation bubble's screen position across service restarts, correct drag direction and edge snapping, and keep each bubble's avatar tied to its conversation.
- **[FIX] Independent Chat Head window:** Open the service-owned expanded overlay directly; switch conversations inside that same window, minimize without removing the bubble, or close the selected bubble.
- **[IMPROVEMENT] Update download diagnostics:** Show DownloadManager state and pause/failure reasons, and record status transitions and stalled-at-zero progress in private on-device diagnostics.
- **[FIX] Stuck update downloads:** Retry a stale paused request with a fresh transfer instead of reopening the same request at zero bytes.
- **[FIX] Hidden download access:** Hiding the progress panel no longer loses the active download; Settings shows Downloading and reopens the existing transfer.
- **[FIX] Download cancellation:** Cancel remains the explicit action to stop and remove the active APK download.
- **[IMPROVEMENT] Session polling:** Remove the extra periodic Facebook thread-list request used only for background session validation while retaining FCA checkpoint and session-invalid handling.
- **[FIX] Inbox loading:** Avoid optional profile lookups that delay the conversation list, allow slower thread requests to complete, and show a retry state instead of a false empty inbox when loading fails.
- **[FIX] Real-time message sync:** Render wrapped incoming message events immediately and coalesce overlapping refreshes so newer messages are fetched after an active refresh completes.
- **[SAFETY] User-controlled Android runtime:** Disable bot-only scheduling, humanizer behavior, saved-credential auto-login and remote control; stop login when Facebook presents a security checkpoint.
