"use strict";

const assert = require("node:assert/strict");
const { EventEmitter } = require("node:events");
const { createParseDelta, createUnsendMessageCommand } = require("../dist/index.js");

class FakeMqtt extends EventEmitter {
  publish(topic, raw, _options, callback) {
    const request = JSON.parse(raw);
    if (callback) callback(null);
    queueMicrotask(() => {
      this.emit("message", "/ls_resp", Buffer.from(JSON.stringify({
        request_id: request.request_id,
        payload: {}
      })));
    });
  }
}

async function main() {
  const events = [];
  const ctx = {
    globalOptions: { listenEvents: true, selfListen: true },
    userID: "bot-user",
    mqttClient: new FakeMqtt(),
    wsReqNumber: 0,
    wsTaskNumber: 0
  };
  const parseDelta = createParseDelta({ parseAndCheckLogin: () => (value) => value });
  const reaction = {
    deltaMessageReaction: {
      threadKey: { threadFbId: "thread-42" },
      messageId: "message-99",
      reaction: "😡",
      senderId: "admin-1",
      userId: "admin-1"
    }
  };
  const payload = Buffer.from(JSON.stringify({ deltas: [reaction] }));
  parseDelta({}, {}, ctx, (_error, event) => events.push(event), {
    delta: { class: "ClientPayload", payload }
  });

  assert.equal(events.length, 1);
  assert.equal(events[0].type, "message_reaction");
  assert.equal(events[0].threadID, "thread-42");
  assert.equal(events[0].messageID, "message-99");
  assert.equal(ctx._messageThreadById.get("message-99"), "thread-42");

  const calls = [];
  const unsend = createUnsendMessageCommand({
    ctx,
    generateOfflineThreadingID: () => "123456789",
    logError: (scope, error) => calls.push({ scope, error })
  });

  // GoatBot's documented/used legacy call: api.unsendMessage(messageID, callback).
  let callbackResult;
  const result = await unsend("message-99", (error, value) => {
    assert.ifError(error);
    callbackResult = value;
  });
  assert.equal(result.success, true);
  assert.equal(callbackResult.success, true);

  // Explicit thread ID remains supported.
  const explicitResult = await unsend("message-100", "thread-100");
  assert.equal(explicitResult.success, true);

  // A legacy call without known thread context fails clearly instead of
  // serializing a callback as thread_key or sending a malformed request.
  await assert.rejects(unsend("unknown-message"), /threadID is required/);
  assert.equal(calls.length, 1);
  console.log("Legacy reaction-triggered unsend compatibility tests passed.");
}

main().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
