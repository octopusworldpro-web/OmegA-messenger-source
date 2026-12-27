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


// Startup must render a usable local screen instead of leaving the user on the
// full-screen runtime bootstrap page. Login actions stay disabled until ready.
assert.match(source, /showLogin\(null\)\s*if \(isChatHeadWindow\)/,
  "the local sign-in shell must be shown before runtime startup");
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
const runtimeStart = body.indexOf("startMessengerRuntime()");
const networkStart = body.indexOf('MessengerUpdates.latest("stable")');
assert.ok(runtimeStart >= 0, "Stable startup must start the local runtime");
assert.ok(networkStart > runtimeStart,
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

assert.match(source, /sourceHasRealPreview/,
  "E2EE inbox merge must distinguish real previews from generic placeholders");
assert.match(source, /existingPreviewIsPlaceholder/,
  "A real E2EE preview must replace generic Messenger placeholders");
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
