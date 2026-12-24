# OmegA Messenger — Cumulative Beta What's New

- **[IMPROVEMENT] Smaller Android APK:** Compress native Android libraries inside the APK to reduce download size without removing app features, changing the UI, or minifying runtime code.

- **[FIX] Encrypted media bridge:** Connect Android's E2EE composer and attachment download action to the existing Signal/Noise media transport for encrypted images, videos, audio/voice, stickers, and documents. Encrypted media never uses the regular FCA upload path.
- **[FIX] Android E2EE media build:** Match gomobile's 64-bit integer parameters for media dimensions and duration so the Android Kotlin module compiles.
- **[FIX] E2EE read receipt build:** Include the Go formatting package used for read-receipt validation so the Android Kotlin module compiles.
- **[FIX] Messenger read receipts:** Send read watermarks through Messenger's local-sync thread task using the newest loaded message timestamp; retain the FCA read path as a fallback when the secure bridge is unavailable.

This file is the running record of user-visible changes made after the latest verified Stable release. It is the source for the next Stable release's What's New notes.

## Release baseline

- Latest verified Stable: **0.1.7**
- Stable tag: [`v0.1.7`](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/v0.1.7)
- Stable APK: [omega-messenger-stable.apk](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/download/v0.1.7/omega-messenger-stable.apk)
- Stable release manifest: [latest-stable.json](https://github.com/nirzon-islam/OmegA-Messenger-Releases/blob/main/latest-stable.json)
- Latest published Beta: [`0.1.7-beta.125`](https://github.com/nirzon-islam/OmegA-Messenger-Releases/releases/tag/beta-0.1.7-beta.125)
- Latest Beta manifest: [latest-beta.json](https://github.com/nirzon-islam/OmegA-Messenger-Releases/blob/main/latest-beta.json)
- Next Beta sequence: **0.1.7-beta.N**, where N is this repository's Android workflow run number.

## Next Beta release notes
- **[FIX] Beta update download startup:** check that Android's Download Manager system provider is installed and enabled before enqueueing; report a clear actionable error instead of silently retrying a disabled provider.
- **[FIX] Beta APK destination collisions:** give each initial and recovery Beta request a versioned unique filename, while leaving the Stable download filename unchanged.
- **[IMPROVEMENT] Download request diagnostics:** attach an app-specific User-Agent and APK Accept header; record safe enqueue/provider diagnostics and reject invalid DownloadManager request IDs.

## Included in Stable 0.1.6

### Changes delivered during Beta 0.1.6 development

- **[FIX] Resumable update downloads:** Keep the DownloadManager ID while the user hides the progress panel; reopen the existing progress view from Check for Updates, resume tracking after returning to the app, and avoid enqueuing a duplicate for the same APK URL. Cancel remains the explicit action that stops and removes the download.
- **[UI] Conversation long-press menu:** Show a Messenger-style action sheet for a conversation, with Open conversation, Conversation details, Mute notifications, Archive/Unarchive, and Delete actions.
- **[UI] Messenger-style Menu navigation:** Replace the Settings navigation tab and gear icon with a three-line hamburger icon and Menu label; retain the existing settings content inside that Menu screen.

- **[FIX] Reply context:** Resolve reply/quote metadata recursively through nested FCA payload containers and look up referenced message IDs in loaded history. Show the original sender and quoted text/attachment preview in both the main conversation and expanded Chat Head overlay.
- **[FEATURE] User-controlled Chat Heads:** Chat Heads stay off by default; users can enable them in Menu and grant Android Display over other apps access. A draggable conversation bubble can be opened from the conversation long-press menu; tapping it opens a service-owned floating overlay with conversation history and user-initiated text sending.
- **[UI] Chat Heads permission guidance:** Replace the Chat Heads checkbox with an ON/OFF switch and show a Bengali step-by-step guide for Android's restricted-settings and Display over other apps permissions before opening system settings.
- **[FEATURE] Shared Messenger Chat Head UI:** A tapped bubble opens the actual MainActivity chat list and conversation screen in a floating window. The message renderer, reply context, attachments, reactions, formatting, composer, and send flow are shared with the in-app experience rather than duplicated in a simplified Chat Head renderer.
- **[FIX] Chat Head dismissal:** Add a visible close target while dragging a bubble and dedicated Minimize and Close Chat Head controls in the overlay panel; minimizing keeps its bubble active.
- **[FIX] Notification-triggered Chat Heads:** When Chat Heads are enabled and overlay access is granted, an incoming message adds or updates that conversation's bubble automatically. This bubble trigger works independently of Android notification-posting permission; the normal message notification is still shown only when that permission is granted.

- **[FIX] Beta DownloadManager stall:** inspect Android's system download-provider availability before starting, use unique Beta destination names to avoid existing-file collisions, and add request headers plus safe provider/enqueue diagnostics.
