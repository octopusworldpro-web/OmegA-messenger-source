# OmegA Messenger — Cumulative Beta What's New

This file is the running record of user-visible changes made after the latest verified Stable release. It is the source for the next Stable release's What's New notes.

## Release baseline

- Latest verified Stable: **0.1.6**
- Stable tag: [`v0.1.6`](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/v0.1.6)
- Stable APK: [omega-messenger-stable.apk](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/download/v0.1.6/omega-messenger-stable.apk)
- Stable release manifest: [latest-stable.json](https://github.com/nirzon-islam/OmegA-Messenger-Releases/blob/main/latest-stable.json)
- Latest published Beta: [`0.1.6-beta.528`](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/beta-0.1.6-beta.528)
- Latest Beta manifest: [latest-beta.json](https://github.com/nirzon-islam/OmegA-Messenger-Releases/blob/main/latest-beta.json)
- Next Beta sequence: **0.1.6-beta.529**, allocated from the latest Beta manifest.

## Next Beta release notes

<!-- Add only user-visible changes included in the next Beta commit as: - **[FEATURE]** ... -->
No Beta changes are queued yet.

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
- **[FIX] Chat Head positioning and task isolation:** Preserve each conversation bubble's screen position across service restarts, correct left/right drag direction and edge snapping, keep avatars tied to the right conversation, and open bubble conversations in a separate single-task floating window without bringing the main app task forward.
- **[FIX] Independent Chat Head window:** Bubble taps now open the service-owned expanded overlay directly instead of launching the separate MainActivity-based floating Activity. Switching from the overlay's conversation list stays inside that same expanded window; minimize dismisses only the expanded panel, while closing removes the selected bubble.
\n### Beta updater diagnostics\n\n- **[FIX] Update download diagnostics:** Show Android DownloadManager state and pause/failure reasons instead of displaying only bytes received; record status transitions and stalled-at-zero progress in private on-device debug logs. Preserve resumable downloads, Hide, and explicit Cancel behavior.

### Beta updater retry fix

- **[FIX] Stuck update downloads:** When the user retries an update, discard a previously paused DownloadManager request and enqueue a fresh transfer instead of reopening the same request at 0 bytes. Corrected DownloadManager status diagnostics so Android CI can compile them.

### Update download Hide behavior
- Hiding the progress dialog no longer causes the saved DownloadManager request to be discarded on the next update check.
- Check for Updates can reopen the same existing download progress, including when Android temporarily reports the request as paused.
- The existing Cancel download action and other updater features remain unchanged.

### Session polling stability
- Removed the extra one-minute Facebook thread-list request used only for background session validation.
- Kept the existing FCA checkpoint/session-invalid event handling; normal message polling and user-initiated actions remain unchanged.


### Beta updater simplification and hidden-download access

- **[FIX] Stable-style update downloads:** Restore the straightforward Android DownloadManager enqueue flow instead of reusing old requests during a new update check.
- **[IMPROVEMENT] Hidden download access:** After Hide, Settings shows **Downloading** in place of **Check for Updates**; tapping it reopens the existing download progress. Cancel remains available to stop and remove the download.


## Pending changes for the next Stable release

No post-0.1.6 user-visible changes have been recorded yet.
