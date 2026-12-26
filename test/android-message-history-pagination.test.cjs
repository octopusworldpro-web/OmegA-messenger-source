"use strict";

const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");

const root = path.join(__dirname, "..");
const bridgePath = path.join(root, "android", "app", "src", "main", "assets", "node", "main.js");
const bridgeSource = fs.readFileSync(bridgePath, "utf8");
const activityPath = path.join(root, "android", "app", "src", "main", "java", "com", "omega", "messenger", "MainActivity.kt");
const activitySource = fs.readFileSync(activityPath, "utf8");
const historyPath = path.join(root, "src", "domains", "threads", "queries", "get-thread-history.ts");
const historySource = fs.readFileSync(historyPath, "utf8");

function switchCase(source, name) {
  const marker = "case '" + name + "': {";
  const start = source.indexOf(marker);
  const end = source.indexOf("\n    case '", start + marker.length);
  assert.notEqual(start, -1, name + " bridge handler must exist");
  assert.notEqual(end, -1, name + " bridge handler must have a clear boundary");
  return source.slice(start + marker.length, end);
}

function method(source, name) {
  const marker = "private fun " + name + "(";
  const start = source.indexOf(marker);
  const end = source.indexOf("\n    private fun ", start + marker.length);
  assert.notEqual(start, -1, name + " method must exist");
  assert.notEqual(end, -1, name + " method must have a clear boundary");
  return source.slice(start, end);
}

const threadBody = switchCase(bridgeSource, "threads");
const messagesBody = switchCase(bridgeSource, "messages");
assert.match(threadBody, /while \(rowsById\.size < limit && pages < 9\)/,
  "normal Messenger inbox paging must use the 0.1.7 multi-page thread-list path");
assert.match(messagesBody, /return \{ messages: safeValue\(rows\) \}/,
  "the bridge must return the original FCA history page to Android");
assert.doesNotMatch(messagesBody, /orderedRows|timestampOf|hasMore/,
  "the bridge must not sort or invent a hasMore cursor for the 0.1.7 history path");

const refreshBody = method(activitySource, "refreshMessages");
assert.match(refreshBody, /isFacebookHistoryRateLimitActive/,
  "normal Messenger refresh must respect the account-wide Facebook history throttle");
assert.match(refreshBody, /recordFacebookHistoryRateLimit\(error\)/,
  "a throttled first-page request must activate the retry backoff");
assert.match(refreshBody, /clearFacebookHistoryRateLimit\(\)/,
  "a successful first-page history response must clear the retry backoff");

const olderBody = method(activitySource, "loadOlderMessages");
assert.match(olderBody, /val oldest = currentMessages\.optJSONObject\(0\)/,
  "older pagination must use the oldest loaded message as its cursor");
assert.match(olderBody, /val before = oldest\.optLong\("timestamp", 0L\)/,
  "the old Messenger pagination path must use the message timestamp cursor");
assert.match(olderBody, /E2EEBridgeManager\.fetchHistory\(/,
  "encrypted conversations must continue to use the separate E2EE archive history source");
assert.match(olderBody, /FcaBridgeClient\.call\("messages", JSONObject\(\)\.put\("threadId", threadId\)\.put\("limit", 30\)\.put\("before", before\)\)/,
  "normal Messenger groups must fetch older messages through the original FCA history request");
assert.match(olderBody, /isFacebookHistoryRateLimitActive/,
  "older-message pagination must pause during a Facebook history throttle");
assert.match(olderBody, /recordFacebookHistoryRateLimit\(error\)/,
  "a throttled older-page request must activate the retry backoff");
assert.doesNotMatch(olderBody, /isMqttGroupThread|renderedStart/,
  "the group route must use the same proven 0.1.7 paging flow instead of a special bypass");

const e2eeParserBody = method(activitySource, "parseE2EEHistoryPage");
assert.match(e2eeParserBody, /source\.optString\("id"\)\.trim\(\)/,
  "E2EE archive parsing must retain the Stable 0.1.8 message-ID contract");
assert.match(e2eeParserBody, /page\.optBoolean\("hasMoreBefore", false\)/,
  "E2EE archive pagination must use Messenger's hasMoreBefore cursor flag");
assert.doesNotMatch(e2eeParserBody, /source\.optString\("messageId"|source\.optString\("messageID"|source\.optString\("stanzaId"/,
  "E2EE archive parsing must remain on the verified Stable 0.1.8 parser");

const e2eeFirstPageBody = method(activitySource, "maybeLoadE2EEHistory");
assert.match(e2eeFirstPageBody, /E2EEBridgeManager\.fetchHistory\(sessionUserId, threadId, serverThreadKey, groupHistory, 0L, 50\)/,
  "E2EE first-page history must use the separate 0.1.8 archive transport");

const e2eeEventBody = method(activitySource, "handleE2EEEvent");
assert.match(e2eeEventBody, /applyIncomingMessageEvent\(message\)/,
  "decrypted events must follow the Stable 0.1.8 active-conversation path");
assert.match(e2eeEventBody, /MessageCache\.upsert/,
  "inactive E2EE messages must continue to persist through the encrypted message cache");

const encryptedSendBody = method(activitySource, "sendCurrentMessage");
assert.match(encryptedSendBody, /sendEncryptedTextBlocking\(threadId/,
  "encrypted sends must use the Stable 0.1.8 thread routing");
assert.doesNotMatch(encryptedSendBody, /newEncryptedDirectConversation|encryptedSendThreadId/,
  "new direct-chat routing must not replace the verified 0.1.8 E2EE path");

const renderBody = method(activitySource, "renderMessages");
assert.doesNotMatch(renderBody, /isStandardMqttGroup/,
  "normal groups must not use the later full-history renderer override");
assert.doesNotMatch(renderBody, /messageRenderStartIndices|messageRenderWindowSizes|renderStartIndex|renderEndIndex/,
  "the 0.1.7 renderer must not use the later local-window/full-history bypass");
assert.ok(renderBody.includes("for (index in 0 until messages.length())"),
  "the original renderer must display the complete merged FCA history and let network pagination append older pages");

assert.match(historySource, /1675004\|rate\.\?limit\|too many requests\|throttl/i,
  "GraphQL rate-limit errors must not trigger alternate history documents or Mercury fallback");

const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const runMessagesHandler = new AsyncFunction(
  "payload", "requireContext", "safeValue", "senderProfileCache", "SENDER_PROFILE_TTL_MS",
  messagesBody.replace(/\n {4}\}\s*$/, "")
);

async function run() {
  const fetched = Array.from({ length: 18 }, (_, index) => ({
    messageID: String(18 - index),
    senderID: "42",
    timestamp: String(1_700_000_000 + index),
    body: "message " + index
  }));
  const calls = [];
  const result = await runMessagesHandler(
    { threadId: "group-123", limit: 30, before: 1_699_999_999_000 },
    () => ({ api: { async getThreadHistory(...args) { calls.push(args); return fetched; } } }),
    (value) => value,
    new Map(),
    900_000
  );

  assert.equal(calls.length, 1, "each scroll request must fetch exactly one FCA page");
  assert.deepEqual(calls[0], ["group-123", 30, 1_699_999_999_000]);
  assert.deepEqual(result.messages, fetched,
    "the bridge must preserve the FCA page order for the stable Android normalizer");
  assert.equal(Object.hasOwn(result, "hasMore"), false,
    "the old bridge must not invent a pagination flag from a non-empty page");

  const emptyResult = await runMessagesHandler(
    { threadId: "group-123", limit: 30, before: 1_699_000_000_000 },
    () => ({ api: { async getThreadHistory() { return []; } } }),
    (value) => value,
    new Map(),
    900_000
  );
  assert.deepEqual(emptyResult.messages, []);
  assert.equal(Object.hasOwn(emptyResult, "hasMore"), false);

  console.log("Android message-history baseline tests passed");
}

run().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
