- **[FIX] Message notifications:** keep the authenticated background event long-poll alive through the foreground remote-messaging service; notify for every unmuted incoming message, allow structured mentions through muted conversations, and deliver notifications for foreground and E2EE messages without replacing earlier alerts from the same chat.
- **[FIX] Crash report reliability:** persist fatal crash traces through independent app-private and Downloads storage paths, sync report files before process termination, and retain an emergency fallback when the primary storage writer fails.
- **[FIX] Inbox pagination spinner:** show a clear circular loading indicator at the bottom while older conversations are fetched automatically near the end of the list; derive a fallback cursor when a capped response reports more pages without a usable cursor, and log safe pagination counts.
**[FIX] Build integrity:** restore the bounded conversation-memory cache source and use valid FrameLayout child gravity for the older-message spinner; preserve the existing encrypted disk history and pagination behavior.
- **[FIX] Conversation pagination spinner:** show a compact circular loading indicator in the conversation list while older messages are fetched, instead of the easily missed text-only loading row.
- **[IMPROVEMENT] Bounded conversation memory:** keep only a small, byte-limited LRU set of recently opened conversations in RAM; full history remains in encrypted disk cache. Shut down the dedicated profile lookup executor with the activity.
- **[IMPROVEMENT] Image loading and memory use:** account for actual bitmap bytes in the in-memory LRU cache, coalesce duplicate image requests across repeated message avatars, and decode bounded previews at display resolution to reduce memory pressure.
- **[FIX] Conversation history compatibility:** Retry a failed Facebook thread-history GraphQL response once with the alternate Messenger history document before reporting the conversation as unavailable. Existing parser and session handling remain intact.
- **[FIX] FCA history error diagnostics:** Preserve structured Facebook/FCA error codes and messages in Android bridge logs instead of collapsing object errors to `[object Object]`.
- **[FIX] Inbox pagination cap:** Request Facebook's current 24-thread page size so full pages continue loading as the user scrolls instead of being mistaken for the final page.
- **[FIX] Conversation history compatibility:** Fall back to legacy Mercury history when both GraphQL documents omit the thread node; a valid new conversation with no messages returns an empty history.
- **[FIX] New direct conversations:** Use FCA's direct-recipient Mercury route for the first user-initiated text message to a profile without an existing thread, then adopt Facebook's returned thread ID.
- **[FIX] Read receipts:** Apply Facebook read receipts to the latest eligible outgoing message and send the correct Facebook server thread key when marking encrypted conversations as read.
- **[FIX] Group replies:** Accept outer-event and snake_case reply metadata/thread keys so valid group replies are not discarded when Facebook changes the event envelope.
- **[FEATURE] Active status:** Enable Facebook presence events and show online/last-active status where Facebook provides it.
- **[FIX] Conversation history and reply persistence:** reconcile in-memory and encrypted disk snapshots on every conversation reopen, persist fetched reply targets and all E2EE reply metadata variants, and keep older loaded pages available after app restart.
- **[FIX] Unsend recovery:** resolve nested Messenger thread keys in background unsend events and prevent cache merges from replacing the retained original message with an unsend tombstone.
- **[FIX] Stable conversation avatars:** reuse the best known sender profile photo across all of that sender's loaded bubbles and persist the resolved avatar metadata to the encrypted cache.
- **[FIX] Inbox pagination cursor:** inspect all supported timestamp fields when deriving the next page cursor so a non-numeric first field cannot block subsequent conversation pages.

# OmegA Messenger — Cumulative Beta What's New

- **[IMPROVEMENT] Smaller Android APK:** Compress native Android libraries inside the APK to reduce download size without removing app features, changing the UI, or minifying runtime code.

- **[FIX] Encrypted media bridge:** Connect Android's E2EE composer and attachment download action to the existing Signal/Noise media transport for encrypted images, videos, audio/voice, stickers, and documents. Encrypted media never uses the regular FCA upload path.
- **[FIX] Android E2EE media build:** Match gomobile's 64-bit integer parameters for media dimensions and duration so the Android Kotlin module compiles.
- **[FIX] E2EE read receipt build:** Include the Go formatting package used for read-receipt validation so the E2EE bridge tests compile.
- **[FIX] Messenger read receipts:** Send read watermarks through Messenger's local-sync thread task using the newest loaded message timestamp; retain the FCA read path as a fallback when the secure bridge is unavailable.

This file is the running record of user-visible changes made after the latest verified Stable release. It is the source for the next Stable release's What's New notes.

## Release baseline

- Latest verified Stable: **0.1.7**
- Stable tag: [`v0.1.7`](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/v0.1.7)
- Stable APK: [omega-messenger-stable.apk](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/download/v0.1.7/omega-messenger-stable.apk)
- Stable release manifest: [latest-stable.json](https://github.com/nirzon-islam/OmegA-Messenger-Releases/blob/main/latest-stable.json)
- Latest published Beta: [`0.1.7-beta.159`](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/beta-0.1.7-beta.159)
- Latest Beta manifest: [latest-beta.json](https://github.com/nirzon-islam/OmegA-Messenger-Releases/blob/main/latest-beta.json)
- Next Beta sequence: **0.1.7-beta.N**, where N is this repository's Android workflow run number.

## Next Beta release notes
- **[FIX] Messenger mute-aware notifications:** refresh server-owned `mute_until` metadata before foreground/background notification decisions, resolve active conversations outside the first inbox page, and synchronize the encrypted thread cache; structured self-mentions still bypass mute.
- **[FIX] Foreground/background event polling:** enforce one shared MQTT event long-poll across the Activity and background service, suppress overlapping requests during app lifecycle transitions, and add a short retry delay for skipped/failed polls.
- **[IMPROVEMENT] Session request stability:** stop the background poll generation when the foreground start action arrives, avoiding a stale background poll competing with the active screen.

- **[FIX] Facebook history response compatibility:** recognize additional message-list/edge/page envelope variants, safely identify message arrays under renamed Facebook response keys, and include sanitized response-shape diagnostics when the server returns an unknown envelope.
- **[FIX] E2EE reply previews:** resolve quoted encrypted messages by paging the decrypted local E2EE history instead of sending encrypted message IDs to the ordinary FCA history endpoint; bound retries and cache failures briefly.
- **[IMPROVEMENT] Inbox request pacing:** coalesce event-driven inbox reconciliation and enforce a 15-second cooldown so incomplete event bursts do not trigger repeated full thread-list requests.
- **[FIX] E2EE inbox sync recovery:** release the per-generation sync guard after a terminal failure so a later authenticated reconnect can retry the inbox sync.

- **[FIX] Inbox cursor compatibility:** discard a cursor row only when Facebook actually echoes it; retain valid first rows when the server already returns an exclusive older page.
- **[FIX] Reply target history compatibility:** resolve message connections in the current unwrapped Facebook GraphQL envelope using the requested conversation ID when Facebook omits its legacy thread wrapper.
- **[IMPROVEMENT] Inbox responsiveness:** debounce presence-driven list rendering, merge E2EE inbox updates locally, and defer encrypted older-page sync until the secure socket is connected.
- **[FIX] Messenger-style inbox paging:** initially load 24 conversations, then append the next 24 near the bottom with the loading spinner; preserve existing rows and continue until the server reports no more pages.
- **[UI] WhatsApp-style offline last seen:** show the exact local time as today, yesterday, or a date with the time when a contact is offline; keep Active now for online contacts.
- **[FIX] Conversation history and reply persistence:** reconcile in-memory and encrypted disk snapshots on every conversation reopen, persist fetched reply targets and all E2EE reply metadata variants, and keep older loaded pages available after app restart.
- **[FIX] Unsend recovery:** resolve nested Messenger thread keys in background unsend events and prevent cache merges from replacing the retained original message with an unsend tombstone.
- **[FIX] Stable conversation avatars:** reuse the best known sender profile photo across all of that sender's loaded bubbles and persist the resolved avatar metadata to the encrypted cache.
- **[FIX] Inbox pagination cursor:** inspect all supported timestamp fields when deriving the next page cursor so a non-numeric first field cannot block subsequent conversation pages.
- **[FIX] Unified offline message cache and reconnect sync:** persist normal FCA/MQTT and decrypted E2EE messages in the same Android-Keystore AES-GCM conversation cache; background message events update that cache while the UI is closed, network restoration wakes the background event poller, cached conversations render before quiet reconciliation, and duplicate E2EE history requests are coalesced.
- **[FIX] Unified private update downloads:** Stable and Beta now use the same in-app OkHttp downloader, resumable private temporary storage, automatic network retry, SHA-256 verification, and Android's installer handoff; no APK is written to public Downloads.
- **[FIX] Beta update download startup:** check that Android's Download Manager system provider is installed and enabled before enqueueing; report a clear actionable error instead of silently retrying a disabled provider.
- **[FIX] Beta APK destination collisions:** give each initial and recovery Beta request a versioned unique filename, while leaving the Stable download filename unchanged.
- **[IMPROVEMENT] Download request diagnostics:** attach an app-specific User-Agent and APK Accept header; record safe enqueue/provider diagnostics and reject invalid DownloadManager request IDs.
- **[FIX] Inbox identity:** match Facebook participant IDs consistently when resolving direct-conversation names, including numeric/string ID variants.
- **[FIX] Inbox pagination:** fetch additional older conversation pages as the inbox is scrolled and merge them with the existing encrypted/local cache without dropping rows.
- **[FIX] Group reply context:** recover reply target IDs from nested reply/replied/quoted fields even when the original message is not in the loaded history, then fetch the original message for the quote bubble.
- **[FIX] E2EE inbox recovery:** allow Messenger local-sync thread-range synchronization to survive slower socket recovery instead of timing out after 30 seconds.
- **[UI] Inbox shortcuts:** replace the Saved Messages shortcut with a Facebook-logo in-app browser button, reduce the top action button sizes, and move Saved Messages into Menu.
- **[UI] Browser controls:** move Back, Forward, Reload, Copy Link, and Open in Chrome into a Chrome-style three-dot overflow menu.
- **[FIX] E2EE participant names:** retain participant-name sync rows across thread-cache timing and update blank cached names; use real participant names instead of generic encrypted placeholders when available.
- **[FIX] Encrypted photo rendering:** classify attachments using MIME/content type and filename extension when Facebook labels an image as a generic file, so photos render and open as images.
- **[FIX] Group reply metadata compatibility:** preserve both "reply" and "replied" GraphQL field variants, including group quoted-message metadata, before Android reply resolution; accept camelCase messageThread/threadKey response aliases in history parsing.
- **[FIX] Audio attachment classification and diagnostics:** infer audio from common audio filename extensions when a provider supplies a generic MIME type; for encrypted audio/document media, send a supplied caption as a separate encrypted text message instead of rejecting the attachment; record safe MIME, byte-size, media-type, and send-stage diagnostics without logging file contents.
- **[FIX] Native E2EE inbox discovery:** Wait for Messenger's initial local-sync inbox range, fetch older inbox pages, cache encrypted direct/group thread metadata, and create/update thread-cache entries from live encrypted messages. Retry transient "socket is not open" page-send failures with bounded backoff without touching saved E2EE keys or history.
- **[FIX] E2EE participant identity:** resolve encrypted direct-chat names from Messenger contact-participant sync rows instead of displaying a fabricated thread-ID label; propagate contact names that arrive after their participant rows into the cached Inbox title.
- **[FIX] Hybrid E2EE archive history:** retain both Messenger ThreadJID and server ThreadKey and send the distinct identifiers in Secure Storage range-restore requests.
- **[IMPROVEMENT] Inbox refresh efficiency:** refresh the conversation list only for incoming message events in other threads, not every receipt or non-message event.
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
- **[FIX] Messenger mute-aware notifications:** sync server-owned `mute_until` metadata before foreground/background notification decisions, resolve active conversations outside the first inbox page, and preserve the encrypted thread cache; structured self-mentions bypass mute.
- **[FIX] Android Keystore AES-GCM initialization:** let Android Keystore generate the randomized IV during encryption; preserve the existing encrypted file format and legacy decrypt compatibility. Fixes the post-login `Caller-provided IV not permitted` failure.
- **[FIX] Background E2EE session freshness:** use the refreshed cookie returned by verified FCA session restoration when reconnecting the encrypted transport.
- **[FIX] Encrypted local data at rest:** Encrypt session cookies and ordinary thread/message snapshots with Android Keystore AES-GCM; upgrade existing plaintext files only after successful verification.
- **[FIX] Background E2EE delivery:** Restore encrypted transport from the verified background session and deliver muted-aware encrypted notifications without FCA quick reply.
- **[FIX] Chat Head encrypted-chat safety:** Prevent known E2EE conversations from loading history or sending through the ordinary FCA path in the floating overlay.
- **[FIX] Beta download retry collision:** Use a unique destination filename for each replacement request.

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
