const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");

const activityPath = path.join(
  __dirname, "..", "android", "app", "src", "main", "java",
  "com", "omega", "messenger", "MainActivity.kt"
);
const source = fs.readFileSync(activityPath, "utf8");
const nodeRuntimePath = path.join(
  __dirname, "..", "android", "app", "src", "main", "java",
  "com", "omega", "messenger", "NodeRuntime.kt"
);
const nodeRuntime = fs.readFileSync(nodeRuntimePath, "utf8");
const updatesPath = path.join(
  __dirname, "..", "android", "app", "src", "main", "java",
  "com", "omega", "messenger", "MessengerUpdates.kt"
);
const updatesSource = fs.readFileSync(updatesPath, "utf8");
assert.match(updatesSource, /omega_check=\$\{System\.currentTimeMillis\(\)\}/,
  "every update check must bypass stale CDN manifest responses");
assert.match(updatesSource, /connection\.useCaches = false/,
  "manifest requests must disable URLConnection caching");
assert.match(updatesSource, /Cache-Control", "no-cache, no-store, max-age=0"/,
  "manifest requests must explicitly forbid cached responses");
assert.match(updatesSource, /Pragma", "no-cache"/,
  "manifest requests must send legacy no-cache directive");


// Existing saved sessions must be checked silently in the background. Do not
// render the sign-in page until runtime readiness confirms no saved session.
const createStart = source.indexOf("override fun onCreate(savedInstanceState: Bundle?)");
const createEnd = source.indexOf("protected fun routeToChatHeadConversation", createStart);
assert.notEqual(createStart, -1);
assert.notEqual(createEnd, -1);
const createBody = source.slice(createStart, createEnd);
assert.doesNotMatch(createBody, /showLogin\(null\)/,
  "startup must not flash the login page while checking a saved session");
assert.ok(createBody.includes("setContentView(root)\\n        showStartupSplash()"),
  "the launch window must show a branded surface immediately instead of a blank black root");
assert.ok(source.includes("private fun showStartupSplash()"),
  "the startup splash must be a local view and must not depend on network assets");
assert.match(source, /if \(stored == null\) \{\s*handler\.post \{ showLogin\(null\) \}/,
  "show login only after background session lookup confirms there is no saved session");
const loginStart = source.indexOf("private fun showLogin(errorText: String?)");
const loginEnd = source.indexOf("private fun ", loginStart + 20);
assert.notEqual(loginStart, -1, "local sign-in screen must exist");
assert.notEqual(loginEnd, -1, "local sign-in screen must have a boundary");
const loginBody = source.slice(loginStart, loginEnd);
assert.doesNotMatch(loginBody, /root\.addView\(runtimeStatus\)/,
  "the blocking runtime status page must not be embedded in the local sign-in shell");
assert.match(loginBody, /isEnabled = runtimeReady/,
  "sign-in actions must remain disabled until the bridge is ready");
assert.match(source, /runtimeReady = true/,
  "the sign-in actions must be enabled only after the FCA bridge handshake");
assert.match(nodeRuntime, /Thread\(\{ startOnWorker\(appContext, onStatus\) \}/,
  "runtime extraction and native loading must run on a background worker");
assert.match(nodeRuntime, /private fun startOnWorker\(appContext: Context, onStatus: \(String\) -> Unit\)/,
  "runtime bootstrap work must be isolated from the UI-thread entry point");

// A saved account's encrypted inbox must paint while the native runtime
// starts, rather than waiting for FCA bridge readiness.
const runtimeStart = source.indexOf("private fun startMessengerRuntime()");
const prewarmStart = source.indexOf("private fun preloadCachedInboxBeforeRuntime()");
assert.notEqual(prewarmStart, -1, "cached inbox prewarm must exist");
const runtimeEnd = source.indexOf("\n    private fun ", runtimeStart + 20);
const runtimeBody = source.slice(runtimeStart, runtimeEnd);
assert.ok(runtimeBody.indexOf("preloadCachedInboxBeforeRuntime()") <
  runtimeBody.indexOf("NodeRuntime.start(this)"),
  "cached inbox prewarm must start before the native runtime");
const prewarmEnd = source.indexOf("\n    private fun startMessengerRuntime()", prewarmStart);
const prewarmBody = source.slice(prewarmStart, prewarmEnd);
assert.match(prewarmBody, /SessionVault\.load\(this@MainActivity\)/,
  "prewarm must resolve the locally saved account without waiting for FCA");
assert.match(prewarmBody, /ThreadCache\.load\(this@MainActivity, stored\.userId, "INBOX"\)/,
  "prewarm must read the account-encrypted inbox snapshot");
assert.match(prewarmBody, /showChats\(refreshRemote = false\)/,
  "cached inbox must render without a premature network refresh");
const showChatsStart = source.indexOf("private fun showChats(");
const showChatsEnd = source.indexOf("\n    private fun scheduleEventDrivenInboxRefresh", showChatsStart);
const showChatsBody = source.slice(showChatsStart, showChatsEnd);
assert.match(showChatsBody, /startupCachedThreadsUserId == sessionUserId/,
  "initial inbox rendering must use the preloaded snapshot");
assert.match(showChatsBody, /if \(refreshRemote\) refreshThreads\(onThreadsLoaded\)/,
  "normal network refresh must remain enabled after session validation");
assert.match(source, /"chats" -> refreshThreads\(\)/,
  "session validation must refresh an already visible cached inbox without rebuilding it");

// A transient Facebook DNS/network failure must keep the local cached inbox
// visible, retain the account identity, and retry session restoration quietly.
const restoreStart = source.indexOf("private fun restoreOrShowLogin()");
const waitingStart = source.indexOf("private fun showSessionRestoreWaiting(reason: String)");
const waitingEnd = source.indexOf("private fun showLogin(errorText: String?)", waitingStart);
assert.notEqual(restoreStart, -1);
assert.notEqual(waitingStart, -1);
assert.notEqual(waitingEnd, -1);
const restoreBody = source.slice(restoreStart, waitingStart);
const waitingBody = source.slice(waitingStart, waitingEnd);
assert.match(restoreBody, /sessionUserId = stored\.userId[\s\S]*showSessionRestoreWaiting\(reason\)/,
  "offline restore must retain the saved account ID before rendering local inbox");
assert.match(waitingBody, /if \(currentScreen != "chats" && currentScreen != "conversation"\)\s*\{\s*showChats\(\)/,
  "offline session restore must show the cached chats UI instead of a blocking wait page");
assert.doesNotMatch(waitingBody, /root\.removeAllViews\(\)/,
  "offline recovery must not replace the app with a network error screen");
assert.match(waitingBody, /handler\.postDelayed\(sessionRestoreRetryTask!!, 10_000L\)/,
  "saved session restoration must retry automatically in the background");
const start = source.indexOf("private fun verifyStableReleaseBeforeStart()");
const end = source.indexOf("private fun scheduleStableExpiry(", start);
assert.notEqual(start, -1, "Stable release startup gate must exist");
assert.notEqual(end, -1, "Stable release startup gate must have a clear boundary");

const body = source.slice(start, end);
const stableRuntimeStart = body.indexOf("startMessengerRuntime()");
const networkStart = body.indexOf('MessengerUpdates.latest("stable")');
assert.ok(stableRuntimeStart >= 0, "Stable startup must start the local runtime");
assert.ok(networkStart > stableRuntimeStart,
  "Stable runtime startup must not wait for the remote release-manifest request");
assert.ok(body.indexOf("scheduleStableReleaseMonitor(installedCode)") < networkStart,
  "Stable expiry monitoring must retry after an offline startup");
assert.match(body, /stable_locked/,
  "the previously verified Stable lock decision must still be enforced");
assert.match(body, /stable_expiry_at/,
  "cached Stable expiry must still be checked while offline");
assert.match(body, /if \(expired\)\s*\{\s*showStableLockedScreen\(\)/,
  "a newly verified expired Stable release must still lock the app");
assert.match(body, /MessengerUpdates\.latest\("stable"\)/,
  "the remote manifest must still be refreshed and validated");
assert.match(body, /verifyBetaReleaseBeforeStart\(\)/,
  "Beta startup must retain its separate access and expiry verification path");


const betaStart = source.indexOf("private fun verifyBetaReleaseBeforeStart()");
const betaEnd = source.indexOf("private fun scheduleBetaExpiry(", betaStart);
assert.notEqual(betaStart, -1, "Beta release startup gate must exist");
assert.notEqual(betaEnd, -1, "Beta release startup gate must have a clear boundary");
const betaBody = source.slice(betaStart, betaEnd);
assert.ok(betaBody.indexOf("requireBetaFirstLaunchPassword(installedCode)") <
  betaBody.indexOf('MessengerUpdates.latest("beta")'),
  "Beta's local password verification must not wait for the remote manifest");
assert.ok(betaBody.indexOf("scheduleBetaReleaseMonitor(installedCode)") <
  betaBody.indexOf('MessengerUpdates.latest("beta")'),
  "Beta expiry monitoring must retry after an offline startup");
assert.match(betaBody, /beta_locked/);
assert.match(betaBody, /beta_expiry_at/);
assert.match(betaBody, /showBetaLockedScreen\(\)/);

const incomingStart = source.indexOf("private fun showIncomingMessagePopup(");
const incomingEnd = source.indexOf("private fun applyIncomingMessageEvent(", incomingStart);
assert.notEqual(incomingStart, -1, "Incoming message popup helper must exist");
assert.notEqual(incomingEnd, -1, "Incoming message popup helper must have a clear boundary");
const popupBody = source.slice(incomingStart, incomingEnd);
assert.match(popupBody, /avatarView\(photo, "", 34\)/,
  "Popup must show avatar without a sender name");
assert.match(popupBody, /setOnClickListener/,
  "Popup must be tappable");
assert.match(popupBody, /smoothScrollTo/,
  "Tapping popup must navigate to the exact message");
assert.match(source, /if \(!wasAtBottom && senderId != sessionUserId\) showIncomingMessagePopup\(message\)/,
  "Popup must appear only for incoming messages while reading older history");
assert.match(source, /row\.tag = "omega_message_" \+ message\.optString\("messageID"\)/,
  "Rendered message rows must be addressable by message ID");

const e2eeMergeStart = source.indexOf("private fun mergeE2EEThreads(");
const e2eeMergeEnd = source.indexOf("private fun participantId(", e2eeMergeStart);
assert.notEqual(e2eeMergeStart, -1);
assert.notEqual(e2eeMergeEnd, -1);
const e2eeMergeBody = source.slice(e2eeMergeStart, e2eeMergeEnd);
assert.match(e2eeMergeBody, /if \(existing\.optString\("snippet"\)\.isBlank\(\) && sourceSnippet\.isNotBlank\(\)\)/,
  "E2EE merge must retain Stable 0.1.8 personal inbox preview behavior");
assert.doesNotMatch(e2eeMergeBody, /sourceHasRealPreview|existingPreviewIsPlaceholder/,
  "do not apply the newer preview merge override that regressed Stable inbox behavior");
assert.match(source, /private fun enrichE2EEThreadPreviews\(/,
  "E2EE inbox rows must hydrate previews from the encrypted local message cache");
assert.match(source, /MessageCache\.load\(this, userId, threadId\)/,
  "Preview hydration must use the account-encrypted local history cache");
assert.match(source, /enrichE2EEThreadPreviews\(requestedUser, requestedFolder, items\)/,
  "Preview hydration must run after inbox data is rendered");
const placeholderStart = source.indexOf("private fun isEncryptedPlaceholderName(");
const placeholderEnd = source.indexOf("private fun participantTitle(", placeholderStart);
assert.notEqual(placeholderStart, -1);
const placeholderBody = source.slice(placeholderStart, placeholderEnd);
assert.match(placeholderBody, /name\.equals\("Messenger", true\)/,
  "Generic Messenger labels must be treated as unresolved E2EE names");
assert.match(placeholderBody, /name\.equals\("Facebook user", true\)/,
  "Generic Facebook user labels must be treated as unresolved E2EE names");

console.log("Android offline startup and incoming-message regression tests passed");


// Foreground Activity must own FCA/E2EE startup. The background service must
// not race it with a second login or an E2EE bridge initialized from stale cookies.
const serviceSource = fs.readFileSync(path.join(
  __dirname, "..", "android", "app", "src", "main", "java",
  "com", "omega", "messenger", "BackgroundMessagingService.kt"
), "utf8");
const foregroundActionStart = serviceSource.indexOf("ACTION_FOREGROUND -> {");
const foregroundActionEnd = serviceSource.indexOf("ACTION_REPLY -> {", foregroundActionStart);
assert.notEqual(foregroundActionStart, -1);
assert.notEqual(foregroundActionEnd, -1);
assert.doesNotMatch(serviceSource.slice(foregroundActionStart, foregroundActionEnd),
  /ensureRuntimeAndSession\(\)/,
  "foreground Activity must own FCA session restoration; background service must not race a second login");
assert.match(serviceSource,
  /if \(!appVisible\) \{[\s\S]{0,260}startE2EEBridge\(/,
  "background service may restore E2EE only when the Activity is not visible");
const foregroundSignals = source.match(/sendBackgroundServiceAction\(BackgroundMessagingService\.ACTION_FOREGROUND\)/g) || [];
assert.ok(foregroundSignals.length >= 4,
  "saved-session restore and all interactive login paths must claim foreground ownership before E2EE startup");


// When Android recreates the Activity while the process-wide Node runtime is
// still booting, the new screen must replace the stale Activity's status listener.
assert.match(nodeRuntime, /@Volatile private var statusListener: \(\(String\) -> Unit\)\? = null/,
  "Node runtime must retain the currently visible Activity status listener");
assert.match(nodeRuntime, /statusListener = onStatus[\s\S]{0,220}if \(!started\.compareAndSet\(false, true\)\)/,
  "every Activity must attach its status listener even when Node is already running");
assert.match(nodeRuntime, /mainHandler\.post \{ statusListener\?\.invoke\(lastStatus\) \}/,
  "a reattached Activity must immediately receive the current runtime state");
assert.match(nodeRuntime, /mainHandler\.post \{ \(statusListener \?: callback\)\.invoke\(value\) \}/,
  "runtime-ready and failure updates must be delivered to the latest Activity");


// Preserve the live inbox view tree before opening a conversation so Back can
// restore it immediately rather than rebuilding every inbox row on the UI thread.
const openConversationStart = source.indexOf("private fun openConversation(");
const openConversationEnd = source.indexOf("\n    private fun ", openConversationStart + 20);
assert.notEqual(openConversationStart, -1, "conversation navigation entry point must exist");
assert.notEqual(openConversationEnd, -1, "conversation navigation entry point must have a boundary");
const openConversationBody = source.slice(openConversationStart, openConversationEnd);
assert.ok(openConversationBody.indexOf("cacheChatsScreenIfVisible()") <
  openConversationBody.indexOf('currentScreen = "conversation"'),
  "the current inbox hierarchy must be cached before entering a conversation");
assert.ok(openConversationBody.indexOf("cacheChatsScreenIfVisible()") <
  openConversationBody.indexOf("root.removeAllViews()"),
  "opening a conversation must not discard the only live inbox view tree");
const backStart = source.indexOf("private fun handleBackNavigation()");
const backEnd = source.indexOf("\n    override fun onStart()", backStart);
const backBody = source.slice(backStart, backEnd);
assert.match(backBody, /currentScreen == "conversation"[\s\\S]{0,300}else showChats\\(currentFolder\\)/,
  "Back from a conversation must return through the cached inbox restoration path");


// Inbox view retention is only valid for the conversation -> inbox transition.
// Other screens must invalidate the retained hierarchy to avoid stale View reuse.
const retainedChatsStart = source.indexOf("private fun showChats(");
const retainedChatsEnd = source.indexOf("\n    private fun ", retainedChatsStart + 20);
const retainedChatsBody = source.slice(retainedChatsStart, retainedChatsEnd);
assert.ok(retainedChatsBody.includes('previousScreen == "conversation") cachedChatsScreenChildren'),
  "cached inbox views may only be restored from a conversation");
for (const screenFunction of ["private fun showPeople()", "private fun showNotifications()", "private fun showSettings()"]) {
  const start = source.indexOf(screenFunction);
  const end = source.indexOf("\n    private fun ", start + 20);
  const body = source.slice(start, end);
  assert.ok(body.includes("cachedChatsScreenChildren = null"),
    screenFunction + " must invalidate retained inbox views");
}

 
// Returning to Chats must not decrypt/read the inbox cache on the Android main thread.
assert.match(retainedChatsBody, /val retainedThreads = if \(folder == previousFolder && threadItems\.length\(\) > 0\)/,
  "Chats navigation must retain the current in-memory inbox snapshot");
assert.match(retainedChatsBody, /val cachedThreads = preloaded \?: retainedThreads \?: JSONArray\(\)/,
  "the first Chats render must use preloaded or in-memory rows without waiting for disk");
assert.doesNotMatch(retainedChatsBody, /ThreadCache\.load\(/,
  "Chats navigation must never perform a synchronous encrypted disk-cache read");


// Mute state must be reconciled from Facebook independently of message arrivals,
// including E2EE display IDs that map to numeric serverThreadKey values.
const muteSyncPath = path.join(
  __dirname, "..", "android", "app", "src", "main", "java",
  "com", "omega", "messenger", "NotificationMuteSync.kt"
);
const muteSync = fs.readFileSync(muteSyncPath, "utf8");
assert.match(muteSync, /fun refreshAll\(context: Context, userId: String, visibleRows: JSONArray\? = null\)/,
  "mute reconciliation must cover the cached inbox without requiring an MQTT message");
assert.match(muteSync, /row\.optString\("serverThreadKey"\)/,
  "E2EE mute lookups must use the Facebook server thread key");
assert.match(muteSync, /updateServerThread\([\s\S]{0,180}entry\.value/,
  "verified server mute state must be published under the E2EE display ID alias");
assert.match(muteSync, /if \(!info\.has\("muteUntil"\)\) continue/,
  "an incomplete Facebook response must not be misread as an unmute");
assert.match(source, /NotificationMuteSync\.refreshAll\(\s*this@MainActivity, sessionUserId/,
  "foreground mute state must refresh on the long-poll cadence even with no message events");

const backgroundPath = path.join(
  __dirname, "..", "android", "app", "src", "main", "java",
  "com", "omega", "messenger", "BackgroundMessagingService.kt"
);
const backgroundSource = fs.readFileSync(backgroundPath, "utf8");
assert.match(backgroundSource, /NotificationMuteSync\.refreshAll\(this@BackgroundMessagingService, userId\)/,
  "background notification suppression must reconcile mute state without message arrivals");
