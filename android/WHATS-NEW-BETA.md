## Next Beta release notes

- **[FIX] Normal MQTT group history:** restore Stable 0.1.7-style full-history rendering and network-backed older-page pagination for ordinary non-E2EE groups; keep E2EE conversations on the separate Stable 0.1.8 encrypted archive path.

- **[FIX] Conversation history rate-limit handling:** enforce Facebook's account-wide `1675004` cooldown across ordinary direct and group history requests; keep already-cached older pages scrollable and leave the separate E2EE archive pagination available while FCA history is paused.

- **[FIX] Messenger group history requests:** match the GraphQL batch form used by the working EryXen FCA implementation and retain Facebook's operation-level errors for accurate diagnostics.
- **[FIX] E2EE history scroll anchoring:** when encrypted archive or cached history is merged, preserve the visible message's screen position; remain at the latest message only when already at the bottom.

- **[FIX] Older history pagination recovery:** Continue paging when FCA or Messenger returns a full 30-message or 50-message page even if its `hasMore` flag is missing or incorrectly false; stop when the next page is empty or contains no new messages.

- **[FIX] Reply preview persistence:** keep cached reply/quote metadata when a refreshed server message omits those fields, so a correct preview does not disappear after a server refresh.
- **[FIX] Message identity during history merge:** prefer messageID/messageId/id aliases before sender-and-timestamp fallback to avoid splitting one message into duplicate records.
- **[FIX] Reply target lookup:** index FCA and GraphQL message ID aliases so replies resolve to the matching original message across payload variants.

- **[FIX] Missing Friend List conversations:** query Messenger thread metadata before treating an unlisted person as a new chat; recover existing conversations into the Inbox cache and load their real history. A genuinely new chat now opens as an empty conversation without invalid GraphQL/Mercury history requests.
- **[FIX] Debug log usability and privacy:** open and refresh at the newest log entries, preserve original subsystem tags, redact exception headers, and add one-tap Copy / Copy to end / Copy all selection actions.
- **[FIX] Message text selection:** enable native text selection inside message bubbles with one-tap Copy to end and Copy all actions while retaining mention links and bubble-level message actions.
- **[FIX] Pagination diagnostics:** record returned row counts, cursor advancement, oldest message timestamp, and explicit older-history availability for easier diagnosis.
- **[FIX] Inbox refresh continuity:** preserve already-loaded older conversation pages across first-page refreshes, keep the valid pagination cursor, merge participant names/photos without replacing known identities, and deduplicate hybrid E2EE/server thread IDs.
- **[FIX] Friend-list E2EE conversation lookup:** resolve a person's profile ID against Messenger's native encrypted direct-thread cache and its server/JID mapping before opening history; adopt the native thread if local-sync discovers it after the conversation opens. Do not force encryption when Messenger has not classified the conversation as E2EE.
- **[FIX] Conversation history boundary:** show the older-messages control only when cached messages remain outside the render window or the history source confirms an older page; empty/new conversations no longer display a false older-history indicator.
- **[FIX] E2EE empty-history handling:** show a proper empty-conversation state when an encrypted chat has no messages, and expose a retry state when an archive page contains messages that could not be decrypted.
- **[FIX] Message timestamp consistency:** prefer precise millisecond timestamp fields, normalize seconds/milliseconds and ISO timestamps through one accessor for ordering, date dividers, bubble times, paging and read watermarks, and never substitute the current time for a missing server timestamp.
- **[FIX] History request recovery:** retry one bounded transient/transport history failure, clean up the older-page spinner container correctly, and release completion callbacks after failed page requests.
- **[IMPROVEMENT] Cache-first inbox paging:** render only the first adaptive page from the encrypted inbox snapshot; reveal older pages through cursor-based scrolling instead of inflating the entire cached list at startup.
- **[IMPROVEMENT] Adaptive inbox paging:** calculate each conversation page from the available app-window height with an additional prefetch buffer; load subsequent pages near the bottom without a fixed 10/12/24-row assumption.
- **[UI] Background battery guide:** add a styled English setup dialog in Menu explaining how to set App battery usage to Unrestricted and opening Android App info.
- **[IMPROVEMENT] Conversation cache hot path:** reuse the existing in-memory snapshot when reopening a chat and skip a redundant deep copy when the renderer receives the same array, avoiding full-history JSON serialization on the navigation path.
- **[IMPROVEMENT] Instant conversation navigation:** retain the inbox view tree while a chat is open and restore it on Back without rebuilding the inbox; render large cached histories in 40-message windows and reveal older cached messages before requesting another network page.
- **[IMPROVEMENT] Instant conversation navigation:** retain the inbox view tree while a chat is open and restore it on Back without rebuilding the inbox; render large cached histories in 40-message chunks and reveal older cached messages before requesting another network page.
- **[FIX] E2EE inbox preview freshness:** replace stale conversation-list snippets when a newer decrypted message arrives, allow duplicate message events to repair a stale preview, normalize timestamp units, and prevent delayed encrypted snapshots from restoring older text.
- **[FIX] E2EE realtime inbox previews:** route decrypted Messenger events through the same incoming-message merge path as FCA/MQTT so the visible inbox row, timestamp, encrypted message cache, and conversation history update together; match hybrid E2EE IDs to server thread keys and keep delayed events from moving previews backwards.
- **[IMPROVEMENT] Background sync recovery:** add a network- and battery-constrained WorkManager health check; preserve the event cursor only for the matching live bridge-stream epoch, and show a user-tappable reconnect notice if Android has stopped the service. The existing foreground service retains Android's `START_STICKY` recovery path; the worker does not bypass background foreground-service launch restrictions, send messages, or mark conversations read.
- **[IMPROVEMENT] Adaptive background history sync:** add per-folder and per-conversation exponential retry backoff, pause history prefetch in Battery Saver or below 15% battery unless charging, require a validated network, and reduce each metered-network batch to two conversations while keeping round-robin fairness.
- **[FIX] Event cursor recovery:** persist event progress only after the full event batch is handled and reset the cursor whenever the embedded Node event stream is recreated, preventing a stale process-local cursor from skipping new events.
- **[FIX] Mute sync and E2EE mute controls:** reconcile each MQTT-delivered conversation event against Messenger's live mute metadata without the 90-second refresh throttle, redraw the visible inbox row immediately, and map E2EE hybrid conversation IDs to their numeric Messenger server thread keys for verified Mute/Unmute actions with both IDs updated in the encrypted inbox cache.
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

- Latest verified Stable: **0.1.8**
- Stable tag: [`v0.1.8`](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/v0.1.8)
- Stable APK: [omega-messenger-stable.apk](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/download/v0.1.8/omega-messenger-stable.apk)
- Stable release manifest: [latest-stable.json](https://github.com/nirzon-islam/OmegA-Messenger-Releases/blob/main/latest-stable.json)
- Latest published Beta: [`0.1.9-beta.260`](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/beta-0.1.9-beta.260)
- Latest Beta manifest: [latest-beta.json](https://github.com/nirzon-islam/OmegA-Messenger-Releases/blob/main/latest-beta.json)
- Next Beta sequence: **0.1.9-beta.N**, where N is this repository's Android workflow run number. Public Beta publication is triggered by a main-branch commit containing `[beta-release]` or a manual dispatch with `publish=true`; ordinary pushes build an Actions artifact only.

## Next Beta release notes

- **[FIX] Conversation-list pagination:** request one adaptive screen-fit page at a time; keep cached E2EE conversations available but reveal them only as the user scrolls, rather than rendering the full Inbox.
- **[FIX] Direct and group message history:** collect multiple short server-capped FCA history pages until the requested message window is full, deduplicate messages, and continue older-page loading only while the timestamp cursor advances.
- **[FIX] E2EE group history parsing:** accept Messenger archive message-ID variants and log group/direct history routing, decrypted row counts, and older-page availability.
- **[IMPROVEMENT] Conversation responsiveness:** skip inbox refresh requests while a conversation is open and cancel queued off-screen refreshes before they occupy the shared message I/O executor.
- **[IMPROVEMENT] Reaction responsiveness:** apply verified MQTT reactions locally and avoid fetching the full message history again when the target message is already loaded.
- **[IMPROVEMENT] Profile lookup efficiency:** deduplicate participant profile lookups and add a retry cooldown so missing profiles are not requested repeatedly on every inbox refresh.
- **[IMPROVEMENT] Isolated inbox I/O:** move inbox refresh, paging, E2EE snapshot and preview-cache work to a dedicated executor so slow thread requests cannot queue ahead of message sends/history.
- **[IMPROVEMENT] Non-blocking message persistence:** save reaction/unsend cache snapshots off the UI thread and avoid cloning unchanged messages when applying a reaction.
- **[IMPROVEMENT] Beta version line:** align the next Beta builds with the next Stable target using `0.1.9-beta.N`.

## Pending changes for the next Stable release
- **[FIX] Messenger mute controls:** add server-confirmed Mute/Unmute actions to conversation menus, use FCA's documented zero-second unmute and -1 indefinite mute values, refresh the thread's mute state after each change, and replace the placeholder emoji with a vector muted-bell icon.
- **[FIX] Messenger group mute sync:** correct numeric thread-ID validation for targeted mute lookups, refresh server mute metadata when the inbox loads, and show a muted indicator beside muted conversations while sharing the same mute decision with notifications.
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

- [UX] Faster return from Menu, People and Notifications: preserve and restore the existing inbox view tree and scroll position instead of rebuilding the conversation list.
- [UI] Messenger-style message date separators: show Today, Yesterday, weekday names for recent days, and full dates for older messages; parse numeric and ISO timestamps consistently.
- **[FIX] Reply detection after refresh:** Keep cached reply/quote metadata when refreshed server rows omit those fields, so an initially correct reply preview does not disappear after synchronization.
- **[FIX] Canonical message identity:** Prefer Facebook/FCA message ID aliases before creating fallback sender/timestamp keys, preventing one message from splitting into duplicate cache entries.
- **[FIX] Reply target resolution:** Index supported message ID aliases and nested message-metadata IDs so replies can resolve their original message across FCA and GraphQL payload variants.
- **[FIX] Group and E2EE history continuity:** Keep the latest loaded messages visible when older history pages are prepended, expanding the rendered message window instead of replacing or clipping the live tail.
