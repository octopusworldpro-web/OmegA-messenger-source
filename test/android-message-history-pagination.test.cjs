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
  .replace(/\n {4}\\}\s*$/, "");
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
