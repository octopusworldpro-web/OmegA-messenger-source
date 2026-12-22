"use strict";

const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { dispatchAutomaticReceipts, createRealtimeListener, createMarkReadCommand } = require("../dist/index.js");
const { resolveMarkAsReadTransport } = require("../dist/session/capability-resolver.js");
const { EventEmitter } = require("node:events");

async function flush() {
  await new Promise((resolve) => setImmediate(resolve));
}

async function main() {
  const calls = [];
  const warnings = [];
  const api = {
    markAsDelivered: (...args) => { calls.push(["delivery", ...args]); },
    markAsRead: (...args) => { calls.push(["read", ...args]); }
  };
  const logger = (message, level) => warnings.push({ message, level });

  dispatchAutomaticReceipts(api, {
    autoMarkDelivery: true,
    autoMarkRead: true
  }, { threadID: "thread-1", messageID: "message-1" }, logger);
  await flush();
  assert.deepEqual(calls, [
    ["delivery", "thread-1", "message-1"],
    ["read", "thread-1", true]
  ]);

  calls.length = 0;
  dispatchAutomaticReceipts(api, {
    autoMarkDelivery: false,
    autoMarkRead: true
  }, { threadID: "thread-2", messageID: "message-2" }, logger);
  await flush();
  assert.deepEqual(calls, [["read", "thread-2", true]]);

  calls.length = 0;
  dispatchAutomaticReceipts(api, {}, { threadID: "thread-3", messageID: "message-3" }, logger);
  await flush();
  assert.deepEqual(calls, []);

  calls.length = 0;
  dispatchAutomaticReceipts(api, {
    autoMarkDelivery: true,
    autoMarkRead: true
  }, { threadID: "", messageID: "message-4" }, logger);
  await flush();
  assert.deepEqual(calls, []);

  const failingApi = {
    markAsDelivered: async () => { throw new Error("delivery unavailable"); },
    markAsRead: async () => { throw new Error("read unavailable"); }
  };
  dispatchAutomaticReceipts(failingApi, {
    autoMarkDelivery: true,
    autoMarkRead: true
  }, { threadID: "thread-5", messageID: "message-5" }, logger);
  await flush();
  assert.equal(warnings.length, 2);
  assert.ok(warnings.every((entry) => entry.level === "warn"));

  // Verify receipts are wired into the actual MQTT incoming-message callback.
  const listenerCalls = [];
  let mqttCallback;
  const listenerApi = {
    markAsDelivered: (...args) => { listenerCalls.push(["delivery", ...args]); },
    markAsRead: (...args) => { listenerCalls.push(["read", ...args]); }
  };
  const ctx = {
    globalOptions: { autoMarkDelivery: true, autoMarkRead: true },
    firstListen: true,
    lastSeqId: "1",
    mqttClient: null
  };
  const attachListener = createRealtimeListener({
    EventEmitter,
    logger: () => undefined,
    emitAuth: () => undefined,
    createMiddlewareSystem: () => ({
      use: () => undefined, remove: () => false, clear: () => undefined,
      list: () => [], setEnabled: () => false, wrapCallback: (fn) => fn, count: 0
    }),
    topics: [],
    listenMqttCore: (_funcs, _api, _ctx, callback) => { mqttCallback = callback; },
    getSeqIDFactory: async () => undefined
  });
  const listen = attachListener({}, listenerApi, ctx);
  listen(undefined, { cycleMs: 0 });
  assert.equal(typeof mqttCallback, "function");
  mqttCallback(null, {
    type: "message", threadID: "thread-live", messageID: "message-live"
  });
  await flush();
  assert.deepEqual(listenerCalls, [
    ["delivery", "thread-live", "message-live"],
    ["read", "thread-live", true]
  ]);

  listenerCalls.length = 0;
  const e2eeMessenger = new EventEmitter();
  e2eeMessenger.flushPendingMessages = () => 0;
  listenerApi.e2ee = { messenger: e2eeMessenger };
  const e2eeListen = attachListener({}, listenerApi, {
    globalOptions: { autoMarkDelivery: true, autoMarkRead: true, selfListen: true },
    userID: "self-user",
    firstListen: true,
    lastSeqId: "1",
    mqttClient: null
  });
  e2eeListen(undefined, { cycleMs: 0 });
  e2eeMessenger.emit("message", {
    id: "e2ee-receipt-1",
    threadId: "123456789.0@msgr",
    senderId: "987654321",
    text: "encrypted inbound",
    timestampMs: Date.now()
  });
  await flush();
  assert.deepEqual(listenerCalls, [
    ["read", "123456789", true]
  ], "E2EE messages use configured read receipts without duplicate delivery receipts");
  await listenerApi.stopListeningAsync();
  listenerApi.e2ee = undefined;

  listenerCalls.length = 0;
  mqttCallback(null, { type: "message_reaction", threadID: "thread-live", messageID: "reaction-1" });
  await flush();
  assert.deepEqual(listenerCalls, []);
  await listenerApi.stopListeningAsync();

  // Exercise raw direct/group MQTT deltas through the real parser and formatter.
  const { createParseDelta } = require("../dist/index.js");
  const parseDelta = createParseDelta({ parseAndCheckLogin: () => (value) => value });
  for (const sample of [
    { label: "direct", threadKey: { otherUserFbId: "id:direct-user-17" }, expected: "direct-user-17" },
    { label: "group", threadKey: { threadFbId: "id:group-thread-42" }, expected: "group-thread-42" }
  ]) {
    const parsedEvents = [];
    const parsedReceiptCalls = [];
    const parsedApi = {
      markAsRead: (...args) => { parsedReceiptCalls.push(args); }
    };
    const parsedCtx = {
      userID: "self-user",
      globalOptions: { selfListen: true, autoMarkRead: true },
      _updateThreadFromMessage: () => undefined
    };
    parseDelta({}, parsedApi, parsedCtx, (_error, event) => parsedEvents.push(event), {
      delta: {
        class: "NewMessage",
        body: "parser receipt regression",
        attachments: [],
        messageMetadata: {
          actorFbId: "sender-user",
          messageId: "message-parser-1",
          timestamp: "1700000000000",
          threadKey: sample.threadKey
        }
      }
    });
    await flush();
    assert.equal(parsedEvents.length, 1, sample.label + " delta should emit one parsed message");
    assert.equal(parsedEvents[0].threadID, sample.expected, sample.label + " parser threadID");
    assert.deepEqual(parsedReceiptCalls, [[sample.expected, true]], sample.label + " AutoSeen must use parsed threadID");
  }

  // Verify the real session capability resolver selects the expected read transport.
  assert.equal(resolveMarkAsReadTransport({
    globalOptions: { pageID: "page-123" }, options: {}, mqttClient: { publish() {} }
  }), "page-http");
  assert.equal(resolveMarkAsReadTransport({
    globalOptions: {}, options: {}, mqttClient: { publish() {} }
  }), "mqtt");
  assert.throws(() => resolveMarkAsReadTransport({
    globalOptions: {}, options: {}, mqttClient: null
  }), /start listening/);

  // markAsRead must not silently queue a read receipt on a known-offline MQTT client.
  let offlinePublishCalled = false;
  const offlineMarkRead = createMarkReadCommand({
    defaultFuncs: {},
    ctx: {
      mqttClient: {
        connected: false,
        publish: () => { offlinePublishCalled = true; }
      }
    }
  });
  let offlineCallbackError;
  const offlineResult = await offlineMarkRead("thread-offline", (error) => {
    offlineCallbackError = error;
  });
  assert.ok(offlineResult instanceof Error);
  assert.match(offlineResult.message, /MQTT client is not connected/);
  assert.equal(offlineCallbackError, offlineResult);
  assert.equal(offlinePublishCalled, false);

  // Connected MQTT publishes preserve the GoatBot threadID and read payload.
  const published = [];
  const connectedMarkRead = createMarkReadCommand({
    defaultFuncs: {},
    ctx: {
      mqttClient: {
        connected: true,
        publish: (topic, payload, options, callback) => {
          published.push({ topic, payload: JSON.parse(payload), options });
          callback(null);
        }
      }
    }
  });
  let connectedCallbackError = "not-called";
  const connectedResult = await connectedMarkRead("group-thread-42", (error) => {
    connectedCallbackError = error;
  });
  assert.equal(connectedResult, null);
  assert.equal(connectedCallbackError, undefined);
  assert.deepEqual(published, [{
    topic: "/mark_thread",
    payload: { threadID: "group-thread-42", mark: "read", state: true },
    options: { qos: 1, retain: false }
  }]);

  // MQTT publish errors reach both the Promise result and legacy callback.
  const publishFailure = new Error("MQTT publish failed");
  const failingMarkRead = createMarkReadCommand({
    defaultFuncs: {},
    ctx: {
      mqttClient: {
        connected: true,
        publish: (_topic, _payload, _options, callback) => callback(publishFailure)
      }
    }
  });
  let publishCallbackError;
  const publishFailureResult = await failingMarkRead("thread-failure", (error) => {
    publishCallbackError = error;
  });
  assert.equal(publishFailureResult, publishFailure);
  assert.equal(publishCallbackError, publishFailure);

  // Reference FCA compatibility: accept Messenger E2EE JIDs as read-thread IDs.
  const jidPublished = [];
  const jidMarkRead = createMarkReadCommand({
    defaultFuncs: {},
    ctx: {
      mqttClient: {
        connected: true,
        publish: (topic, payload, options, callback) => {
          jidPublished.push({ topic, payload: JSON.parse(payload), options });
          callback(null);
        }
      }
    }
  });
  assert.equal(await jidMarkRead("123456789.0@msgr"), null);
  assert.deepEqual(jidPublished[0].payload, {
    threadID: "123456789", mark: "read", state: true
  });
  assert.equal(await jidMarkRead("987654321@g.us"), null);
  assert.deepEqual(jidPublished[1].payload, {
    threadID: "987654321", mark: "read", state: true
  });
  assert.equal(await jidMarkRead("123456789:69@msgr"), null);
  assert.deepEqual(jidPublished[2].payload, {
    threadID: "123456789", mark: "read", state: true
  });

  // GoatBot AutoSeen integration: FCA reads the existing persisted toggle.
  // OFF must suppress E2EE Seen even if FCA autoMarkRead was configured true.
  const originalCwd = process.cwd();
  const botRoot = fs.mkdtempSync(path.join(os.tmpdir(), "omega-fca-autoseen-"));
  try {
    const toggleDir = path.join(botRoot, "scripts", "cmds", "cache");
    fs.mkdirSync(toggleDir, { recursive: true });
    const toggleFile = path.join(toggleDir, "autoseen.json");
    fs.writeFileSync(toggleFile, JSON.stringify({ status: false }));
    process.chdir(botRoot);

    const toggleCalls = [];
    const toggleMessenger = new EventEmitter();
    toggleMessenger.flushPendingMessages = () => 0;
    const toggleApi = { e2ee: { messenger: toggleMessenger },
      markAsRead: (...args) => { toggleCalls.push(args); } };
    const toggleCtx = {
      globalOptions: { autoMarkRead: true, autoMarkDelivery: true, selfListen: true },
      userID: "self-user", firstListen: true, lastSeqId: "1", mqttClient: null
    };
    const attachToggleListener = createRealtimeListener({
      EventEmitter, logger: () => undefined, emitAuth: () => undefined,
      createMiddlewareSystem: () => ({
        use: () => undefined, remove: () => false, clear: () => undefined,
        list: () => [], setEnabled: () => false, wrapCallback: (fn) => fn, count: 0
      }),
      topics: [], listenMqttCore: () => undefined, getSeqIDFactory: async () => undefined
    });
    const toggleListen = attachToggleListener({}, toggleApi, toggleCtx);
    toggleListen(undefined, { cycleMs: 0 });
    toggleMessenger.emit("message", {
      id: "toggle-off-e2ee", threadId: "123456789@msgr",
      senderId: "987654321", text: "off", timestampMs: Date.now()
    });
    await flush();
    assert.deepEqual(toggleCalls, [], "bot AutoSeen OFF must suppress FCA E2EE read receipts");

    fs.writeFileSync(toggleFile, JSON.stringify({ status: true }));
    toggleMessenger.emit("message", {
      id: "toggle-on-e2ee", threadId: "123456789@msgr",
      senderId: "987654321", text: "on", timestampMs: Date.now()
    });
    await flush();
    assert.deepEqual(toggleCalls, [["123456789", true]],
      "bot AutoSeen ON must enable one normalized FCA E2EE read receipt");
    await toggleApi.stopListeningAsync();

    // Invalid, malformed and ambiguous persisted states must fail closed.
    for (const [label, invalidValue] of [
      ["null", "null"],
      ["missing status", JSON.stringify({})],
      ["string status", JSON.stringify({ status: "true" })],
      ["array", JSON.stringify([true])],
      ["primitive", "true"],
      ["malformed JSON", "{invalid"]
    ]) {
      fs.writeFileSync(toggleFile, invalidValue);
      const invalidCalls = [];
      const invalidMessenger = new EventEmitter();
      invalidMessenger.flushPendingMessages = () => 0;
      const invalidApi = {
        e2ee: { messenger: invalidMessenger },
        markAsRead: (...args) => { invalidCalls.push(args); }
      };
      const invalidCtx = {
        globalOptions: { autoMarkRead: true, autoMarkDelivery: true, selfListen: true },
        userID: "self-user", firstListen: true, lastSeqId: "1", mqttClient: null
      };
      const invalidListen = attachToggleListener({}, invalidApi, invalidCtx);
      invalidListen(undefined, { cycleMs: 0 });
      invalidMessenger.emit("message", {
        id: "toggle-invalid-" + label,
        threadId: "123456789@msgr",
        senderId: "987654321",
        text: label,
        timestampMs: Date.now()
      });
      await flush();
      assert.deepEqual(invalidCalls, [], "invalid bot AutoSeen state (" + label + ") must fail closed");
      await invalidApi.stopListeningAsync();
    }
  } finally {
    process.chdir(originalCwd);
    fs.rmSync(botRoot, { recursive: true, force: true });
  }

  console.log("Automatic Messenger receipt tests passed.");
}

main().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
