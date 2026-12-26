"use strict";

const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");

const bridgePath = path.join(__dirname, "..", "android", "app", "src", "main", "assets", "node", "main.js");
const source = fs.readFileSync(bridgePath, "utf8");
const start = source.indexOf("case 'messages': {");
const end = source.indexOf("\n    case 'send': {", start);
assert.notEqual(start, -1, "messages bridge handler must exist");
assert.notEqual(end, -1, "messages bridge handler must end before send handler");

const body = source
  .slice(start + "case 'messages': {".length, end)
  .replace(/\n {4}\}\s*$/, "");

const activityPath = path.join(__dirname, "..", "android", "app", "src", "main", "java", "com", "omega", "messenger", "MainActivity.kt");
const activitySource = fs.readFileSync(activityPath, "utf8");
const refreshStart = activitySource.indexOf("private fun refreshMessages(");
const refreshEnd = activitySource.indexOf("\n    private fun finishMessageRefresh(", refreshStart);
assert.notEqual(refreshStart, -1, "conversation refresh method must exist");
assert.notEqual(refreshEnd, -1, "conversation refresh method must have a clear boundary");
const refreshBody = activitySource.slice(refreshStart, refreshEnd);
assert.match(
  refreshBody,
  /isFacebookHistoryRateLimitActive\(\)\s*&&\s*!isE2EEThread\(threadId, activeThread, activeThreadType\)/,
  "account-wide Facebook history cooldown must block FCA refreshes for direct and group chats, without blocking E2EE"
);
assert.ok(
  refreshBody.indexOf("val activeThread = findThread(threadId)") < refreshBody.indexOf("isFacebookHistoryRateLimitActive()"),
  "thread encryption classification must be known before applying the FCA cooldown"
);
assert.doesNotMatch(activitySource, /isNormalGroupConversation/,
  "normal group chats must not bypass the account-wide Facebook history cooldown");

const olderStart = activitySource.indexOf("private fun loadOlderMessages(");
const olderEnd = activitySource.indexOf("\n    private fun normalizeMessageOrder(", olderStart);
assert.notEqual(olderStart, -1, "older-message pagination method must exist");
assert.notEqual(olderEnd, -1, "older-message pagination method must have a clear boundary");
const olderBody = activitySource.slice(olderStart, olderEnd);
const renderStart = activitySource.indexOf("private fun renderMessages(");
const renderEnd = activitySource.indexOf("\n    private fun ", renderStart + "private fun renderMessages(".length);
assert.notEqual(renderStart, -1, "conversation renderer must exist");
assert.notEqual(renderEnd, -1, "conversation renderer must have a clear boundary");
const renderBody = activitySource.slice(renderStart, renderEnd);
assert.match(
  renderBody,
  /val isStandardMqttGroup = activeThread != null &&\s*isGroupThread\(activeThread\) &&\s*!isE2EEThread\(selectedThreadId, activeThread, activeThreadType\)/,
  "only ordinary MQTT groups must use the restored full-history rendering path"
);
assert.match(
  renderBody,
  /val renderStartIndex = if \(isStandardMqttGroup\) \{\s*0\s*\} else if \(scrollToBottom\)/,
  "ordinary MQTT groups must render from the actual oldest loaded message"
);
assert.match(
  renderBody,
  /val renderEndIndex = if \(isStandardMqttGroup\) \{\s*messages.length\(\)\s*\}/,
  "ordinary MQTT groups must render the complete merged history, retaining both old and latest messages"
);
const mqttGroupClassification = olderBody.indexOf(
  "val isMqttGroupThread = activeThread != null &&"
);
const localRevealIndex = olderBody.indexOf("if (renderedStart > 0 && !isMqttGroupThread)");
const networkCooldownIndex = olderBody.indexOf("if (isFacebookHistoryRateLimitActive()");
const oldestCursorIndex = olderBody.indexOf("val oldest = currentMessages.optJSONObject(0)");
assert.ok(mqttGroupClassification >= 0,
  "standard Messenger groups must be identified for MQTT history pagination");
assert.match(
  olderBody,
  /val isMqttGroupThread = activeThread != null &&\s*isGroupThread\(activeThread\) &&\s*!isE2EEThread\(threadId, activeThread, activeThreadType\)/,
  "MQTT group history routing must explicitly exclude E2EE conversations"
);
assert.ok(localRevealIndex >= 0 && localRevealIndex < networkCooldownIndex,
  "cached-window reveal must remain available to bounded conversations; ordinary MQTT groups render their full merged history");
assert.ok(networkCooldownIndex >= 0 && networkCooldownIndex < oldestCursorIndex,
  "the cooldown must stop only the network-backed older-page request before its cursor/spinner setup");
assert.match(
  olderBody,
  /isFacebookHistoryRateLimitActive\(\)\s*&&\s*!isE2EEThread\(threadId, activeThread, activeThreadType\)/,
  "E2EE archive pagination must remain independent from FCA history throttling"
);
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const runMessagesHandler = new AsyncFunction(
  "payload",
  "requireContext",
  "safeValue",
  "senderProfileCache",
  "SENDER_PROFILE_TTL_MS",
  body
);

async function run() {
  const fetched = Array.from({ length: 18 }, (_, index) => ({
    messageID: String(index + 1),
    senderID: "42",
    timestamp: String(1_700_000_000 + index),
    body: "message " + index
  }));
  const calls = [];
  const result = await runMessagesHandler(
    { threadId: "group-123", limit: 30, before: 1_699_999_999_000 },
    () => ({
      api: {
        async getThreadHistory(...args) {
          calls.push(args);
          return fetched;
        }
      }
    }),
    (value) => value,
    new Map(),
    900_000
  );

  assert.equal(calls.length, 1, "each scroll request must fetch exactly one server page");
  assert.deepEqual(calls[0], ["group-123", 30, 1_699_999_999_000]);
  assert.equal(result.messages.length, 18, "short server pages must be preserved intact");
  assert.equal(result.messages[0].messageID, "1");
  assert.equal(result.messages[17].messageID, "18");
  assert.equal(result.hasMore, true, "a non-empty short page must allow the next older cursor request");
  assert.equal(result.pages, 1);

  const emptyResult = await runMessagesHandler(
    { threadId: "group-123", limit: 30, before: 1_699_000_000_000 },
    () => ({ api: { async getThreadHistory() { return []; } } }),
    (value) => value,
    new Map(),
    900_000
  );
  assert.equal(emptyResult.messages.length, 0);
  assert.equal(emptyResult.hasMore, false, "an empty page must terminate history pagination");

  console.log("Android message-history pagination tests passed");
}

run().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
