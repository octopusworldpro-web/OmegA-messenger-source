"use strict";
const assert = require("node:assert/strict");
const { EventEmitter } = require("node:events");
const fca = require("../dist/index.js");

(async () => {
  const messenger = new EventEmitter();
  messenger.flushPendingMessages = () => 0;
  const ctx = {
    firstListen: true,
    lastSeqId: 1,
    userID: "999999999",
    globalOptions: { selfListen: false, autoReconnect: false },
    tasks: new Map(),
    _updateThreadFromMessage(event) { this.lastE2EEThreadUpdate = event.threadID; }
  };
  const api = { e2ee: { messenger } };
  let mqttCallback;
  const listener = fca.createRealtimeListener({
    EventEmitter,
    logger: () => {},
    emitAuth: () => {},
    createMiddlewareSystem: () => ({
      use: () => true,
      remove: () => true,
      clear: () => {},
      list: () => [],
      setEnabled: () => true,
      wrapCallback: callback => callback,
      count: 0
    }),
    topics: [],
    listenMqttCore: (_funcs, _api, _ctx, callback) => { mqttCallback = callback; },
    getSeqIDFactory: async () => {}
  });
  const received = [];
  const emitter = listener({}, api, ctx, { cycleMs: 0 })((error, event) => {
    assert.equal(error, null);
    received.push(event);
  });
  assert.equal(typeof mqttCallback, "function", "normal MQTT listener initializes alongside E2EE bridge");

  messenger.emit("message", {
    id: "native-dm-1",
    threadId: "123456789.17@msgr",
    senderId: "123456789",
    text: "!ping",
    timestampMs: 1795860000000,
    isGroup: false
  });
  assert.equal(received.length, 1, "decrypted E2EE DM reaches the ordinary FCA callback");
  assert.deepEqual({
    type: received[0].type,
    messageID: received[0].messageID,
    threadID: received[0].threadID,
    senderID: received[0].senderID,
    body: received[0].body,
    isE2EE: received[0].isE2EE
  }, {
    type: "message",
    messageID: "native-dm-1",
    threadID: "123456789",
    senderID: "123456789",
    body: "!ping",
    isE2EE: true
  });
  assert.equal(ctx.lastE2EEThreadUpdate, "123456789");
  assert.equal(ctx._e2eeInboxThreadIds.has("123456789"), true, "inbound E2EE thread is registered for encrypted reply routing");

  const routed = [];
  const send = fca.createE2EESendMessageRouter(
    async () => { throw new Error("E2EE reply must not use legacy MQTT"); },
    {
      isE2EEThread: threadID => ctx._e2eeInboxThreadIds.has(threadID),
      sendDirectText: async (peerID, text) => { routed.push({ peerID, text }); return "encrypted-reply-1"; }
    }
  );
  const reply = await send("pong", received[0].threadID);
  assert.equal(reply.isE2EE, true);
  assert.deepEqual(routed, [{ peerID: "123456789", text: "pong" }]);

  await emitter.stopListeningAsync();
  messenger.emit("message", {
    id: "native-dm-after-stop",
    threadId: "123456789@msgr",
    senderId: "123456789",
    text: "must not dispatch",
    timestampMs: Date.now(),
    isGroup: false
  });
  assert.equal(received.length, 1, "stopping FCA listener detaches the native E2EE bridge");
  console.log("E2EE FCA listener, callback normalization, thread registration and encrypted reply routing integration passed");
})().catch(error => { console.error(error); process.exitCode = 1; });
