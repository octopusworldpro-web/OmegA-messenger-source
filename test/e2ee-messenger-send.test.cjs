"use strict";
const assert = require("node:assert/strict");
const fca = require("../dist/index.js");

class ProtoWriter {
  constructor() { this.parts = []; }
  var(field, value) { this.parts.push(this.v(field * 8), this.v(value)); return this; }
  bytes(field, value) { const b = Buffer.from(value); this.parts.push(this.v(field * 8 + 2), this.v(b.length), b); return this; }
  string(field, value) { return this.bytes(field, Buffer.from(value)); }
  v(value) { let n = BigInt(value), out = []; while (n > 127n) { out.push(Number((n & 127n) | 128n)); n >>= 7n; } out.push(Number(n)); return Buffer.from(out); }
  build() { return Buffer.concat(this.parts); }
}
function applicationTransport(messageApp) {
  const application = new ProtoWriter().bytes(1, messageApp).var(2, 2).build();
  const payload = new ProtoWriter().bytes(1, application).var(3, 0).build();
  const dsm = new ProtoWriter().string(1, "111111111.0@msgr").string(2, "fixture-phash").build();
  const integral = new ProtoWriter().bytes(1, Buffer.from([1, 2, 3])).bytes(2, dsm).build();
  const protocol = new ProtoWriter().bytes(1, integral).build();
  return new ProtoWriter().bytes(1, payload).bytes(2, protocol).build();
}
function textTransport(text, withGroupDistribution = false) {
  const messageText = new ProtoWriter().string(1, text).build();
  const content = new ProtoWriter().bytes(1, messageText).build();
  const payload = new ProtoWriter().bytes(1, content).build();
  const consumer = new ProtoWriter().bytes(1, payload).build();
  const consumerSub = new ProtoWriter().bytes(1, consumer).var(2, 1).build();
  const subProtocol = new ProtoWriter().var(1, 0).bytes(2, consumerSub).build();
  const appPayload = new ProtoWriter().bytes(4, subProtocol).build();
  const messageApp = new ProtoWriter().bytes(1, appPayload).build();
  const application = new ProtoWriter().bytes(1, messageApp).var(2, 2).build();
  const app = new ProtoWriter().bytes(1, application).var(3, 0).build();
  const dsm = new ProtoWriter().string(1, "111111111.0@msgr").string(2, "fixture-phash").build();
  const integral = new ProtoWriter().bytes(1, Buffer.from([1, 2, 3])).bytes(2, dsm).build();
  const ancillary = withGroupDistribution
    ? new ProtoWriter().bytes(2, new ProtoWriter().string(1, "123-456@g.us").bytes(2, Buffer.from("fixture-skdm")).build()).build()
    : new ProtoWriter().build();
  const protocol = new ProtoWriter().bytes(1, integral).bytes(2, ancillary).build();
  return new ProtoWriter().bytes(1, app).bytes(2, protocol).build();
}
let incomingTransport = textTransport("decrypted inbound");
let decryptCallCount = 0;
let failDecryptAtCall = 0;
class FakeSocket {
  constructor() { this.nodes = new Set(); this.closes = new Set(); this.frames = []; this.remoteDeviceId = 17; this.remoteDeviceIds = null; this.failNextAck = false; }
  onNode(fn) { this.nodes.add(fn); return () => this.nodes.delete(fn); }
  onClose(fn) { this.closes.add(fn); return () => this.closes.delete(fn); }
  async sendFrame(frame) {
    const bytes = Buffer.from(frame);
    const node = fca.decodeMessengerNode(bytes);
    if (node.tag === "ack" && this.failNextAck) {
      this.failNextAck = false;
      throw new Error("fixture ACK send failure");
    }
    this.frames.push(bytes);
    if (node.tag === "message" && node.attrs.id) {
      queueMicrotask(() => { for (const fn of [...this.nodes]) fn({ tag: "ack", attrs: { id: node.attrs.id } }); });
    }
  }
  async sendIQ(frame, id) {
    const node = fca.decodeMessengerNode(frame);
    if (node.attrs.xmlns === "w:m") {
      return { tag: "iq", attrs: { id, type: "result" }, content: [{
        tag: "media_conn", attrs: { auth: "test-media-auth", ttl: "300", auth_ttl: "300" },
        content: [{ tag: "host", attrs: { hostname: "rupload.facebook.com" } }]
      }] };
    }
    if (node.attrs.xmlns === "fbid:devices") {
      const jid = node.content[0].content[0].attrs.jid;
      const user = jid.split("@")[0].split(".")[0];
      return { tag: "iq", attrs: { id, type: "result" }, content: [{
        tag: "users", attrs: {}, content: [{
          tag: "user", attrs: { jid: `${user}.0@msgr` }, content: [{
            tag: "devices", attrs: {}, content: (user === "123456789" ? ["43"] : (this.remoteDeviceIds || [this.remoteDeviceId]).map(String)).map((deviceId) => ({ tag: "device", attrs: { id: deviceId } }))
          }]
        }]
      }] };
    }
    if (node.attrs.xmlns === "w:g2") {
      return { tag: "iq", attrs: { id, type: "result" }, content: [{
        tag: "group", attrs: {}, content: [{ tag: "participant", attrs: { jid: "987654321.0@msgr" } }]
      }] };
    }
    throw new Error("unexpected IQ namespace " + node.attrs.xmlns);
  }
  emit(node) { for (const fn of [...this.nodes]) fn(node); }
  close() { for (const fn of [...this.closes]) fn(new Error("closed")); }
}
const socket = new FakeSocket();
const delivered = ["987654321.17", "123456789.43"];
const groupMemberships = new Map();
const encryptedForDevices = [];
const runtime = {
  registrationId: 7,
  identityKey: Buffer.concat([Buffer.from([5]), Buffer.alloc(32, 1)]).toString("base64"),
  signedPreKey: { keyId: 2, publicKey: Buffer.concat([Buffer.from([5]), Buffer.alloc(32, 2)]).toString("base64"), signature: Buffer.alloc(64, 3).toString("base64") },
  preKeys: [],
  store: {
    loadSession: () => true,
    listUnpublishedPreKeyIds: () => [],
    getSenderKeyDistributionRecipients: () => delivered,
    markSenderKeyDistributionDelivered: async () => {},
    clearSenderKeyDistribution: async () => {},
    removeSenderKey: async () => {},
    getGroupMembershipSnapshot: (groupId) => groupMemberships.get(groupId),
    setGroupMembershipSnapshot: async (groupId, members) => groupMemberships.set(groupId, [...members]),
    listGroupMembershipSnapshots: () => [...groupMemberships].map(([groupId, members]) => ({ groupId, members }))
  },
  directMessages: {
    establishSession: async () => {},
    encrypt: async (remote) => { encryptedForDevices.push(remote.deviceId); return { type: 2, body: Buffer.from("ciphertext").toString("base64") }; },
    decrypt: async () => {
      decryptCallCount++;
      if (failDecryptAtCall && decryptCallCount === failDecryptAtCall) throw new Error("fixture decrypt failure");
      return incomingTransport;
    }
  },
  groups: {
    createDistribution: async () => ({ groupId: "123-456@g.us", sender: { name: "123456789", deviceId: 42 }, body: Buffer.from("skdm").toString("base64") }),
    processDistribution: async () => {},
    encrypt: async (groupId, sender) => ({ groupId, sender, body: Buffer.from("group-cipher").toString("base64") }),
    decrypt: async () => incomingTransport
  }
};
(async () => {
  // Direct text sends must wait until constructor-triggered startup has completed.
  let releaseStartup;
  const startupGate = new Promise((resolve) => { releaseStartup = resolve; });
  class DelayedStartupSocket extends FakeSocket {
    constructor() { super(); this.iqCalls = 0; }
    async sendFrame(frame) {
      const node = fca.decodeMessengerNode(Buffer.from(frame));
      if (node.tag === "presence") await startupGate;
      return super.sendFrame(frame);
    }
    async sendIQ(...args) {
      this.iqCalls++;
      return super.sendIQ(...args);
    }
  }
  const delayedSocket = new DelayedStartupSocket();
  const delayedService = new fca.MessengerE2EEService({
    accountId: "123456789", localDeviceId: 42, runtime, socket: delayedSocket,
    signal: { CiphertextMessageType: { PreKey: 3, Whisper: 2 } }
  });
  const startupRacedSend = delayedService.sendDirectText("987654321", "wait for startup");
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(delayedSocket.iqCalls, 0, "direct text send waits before peer/device discovery");
  releaseStartup();
  await startupRacedSend;
  assert.ok(delayedSocket.iqCalls > 0, "peer/device discovery starts after startup resolves");
  delayedService.close();

  const service = new fca.MessengerE2EEService({
    accountId: "123456789", localDeviceId: 42, runtime, socket,
    signal: { CiphertextMessageType: { PreKey: 3, Whisper: 2 } }
  });
  await service.ready;
  const directId = await service.sendDirectText("987654321", "hello direct");
  assert.ok(directId);
  const direct = socket.frames.map((frame) => fca.decodeMessengerNode(frame)).find((node) => node.tag === "message" && node.attrs.id === directId);
  assert.equal(direct.content[0].tag, "participants");
  assert.equal(direct.content[0].content.length, 2);
  assert.equal(direct.content[0].content[0].content[0].attrs.type, "msg");

  let membershipChanges = 0;
  service.on("group_membership_changed", () => membershipChanges++);
  const groupId = await service.sendGroupText("123-456@g.us", "hello group");
  assert.ok(groupId);
  assert.deepEqual(groupMemberships.get("123-456@g.us"), ["123456789.43", "987654321.17"]);
  const group = socket.frames.map((frame) => fca.decodeMessengerNode(frame)).find((node) => node.tag === "message" && node.attrs.id === groupId);
  assert.equal(group.attrs.to, "123-456@g.us");
  assert.equal(group.content.find((child) => child.tag === "enc").attrs.type, "skmsg");
  assert.match(group.attrs.phash, /^2:/);
  socket.remoteDeviceId = 18;
  await service.sendGroupText("123-456@g.us", "after member device change");
  assert.equal(membershipChanges, 1, "device-directory changes automatically rotate the group Sender Key");
  assert.deepEqual(groupMemberships.get("123-456@g.us"), ["123456789.43", "987654321.18"]);

  const received = [];
  // Login can finish before the consumer starts listenMqtt; preserve early DMs until its callback attaches.
  incomingTransport = textTransport("queued before listen");
  socket.emit({
    tag: "message",
    attrs: { from: "987654321.17@msgr", id: "incoming-before-listen", t: "1699999999" },
    content: [{ tag: "participants", attrs: {}, content: [{
      tag: "to", attrs: { jid: "123456789.42@msgr" }, content: [{
        tag: "enc", attrs: { type: "msg" }, content: Buffer.from("pre-listen-cipher")
      }]
    }] }]
  });
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(received.length, 0, "message is queued while no FCA consumer is attached");
  service.on("message", (message) => received.push(message));
  assert.equal(service.flushPendingMessages(), 1, "queued message flushes when FCA consumer attaches");
  assert.equal(received[0].text, "queued before listen");
  incomingTransport = textTransport("decrypted inbound");
  socket.emit({
    tag: "message",
    attrs: { from: "987654321.17@msgr", id: "incoming-direct", t: "1700000000" },
    content: [{
      tag: "participants", attrs: {}, content: [{
        tag: "to", attrs: { jid: "123456789.42@msgr" }, content: [{
          tag: "enc", attrs: { type: "msg" }, content: Buffer.from("direct-cipher")
        }]
      }]
    }]
  });
  socket.emit({
    tag: "message",
    attrs: { from: "123-456@g.us", participant: "987654321.17@msgr", id: "incoming-group", t: "1700000001" },
    content: [{ tag: "enc", attrs: { type: "skmsg" }, content: Buffer.from("group-cipher") }]
  });
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(received.length, 3);
  assert.equal(received[0].threadId, "987654321.17@msgr");
  assert.equal(received[0].text, "queued before listen");
  assert.equal(received[1].threadId, "987654321.17@msgr");
  assert.equal(received[1].text, "decrypted inbound");
  assert.equal(received[2].threadId, "123-456@g.us");
  assert.equal(received[2].senderId, "987654321");
  assert.equal(received[2].isGroup, true, "native group events are explicitly marked as groups");

  // The same inbound stanza delivered concurrently must decrypt and dispatch once.
  const duplicateStanza = {
    tag: "message",
    attrs: { from: "987654321.17@msgr", id: "incoming-duplicate", t: "1700000010" },
    content: [{ tag: "participants", attrs: {}, content: [{
      tag: "to", attrs: { jid: "123456789.42@msgr" }, content: [{
        tag: "enc", attrs: { type: "msg" }, content: Buffer.from("duplicate-cipher")
      }]
    }] }]
  };
  const receivedBeforeDuplicate = received.length;
  socket.emit(duplicateStanza);
  socket.emit(duplicateStanza);
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(received.length, receivedBeforeDuplicate + 1, "concurrent duplicate stanza is dispatched once");
  const duplicateAckCount = socket.frames.map((frame) => fca.decodeMessengerNode(frame))
    .filter((node) => node.tag === "ack" && node.attrs.id === "incoming-duplicate").length;
  assert.equal(duplicateAckCount, 1, "only the successfully processed original stanza is acknowledged");
  socket.emit(duplicateStanza);
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(received.length, receivedBeforeDuplicate + 1, "replayed processed stanza is not dispatched again");
  const replayAckCount = socket.frames.map((frame) => fca.decodeMessengerNode(frame))
    .filter((node) => node.tag === "ack" && node.attrs.id === "incoming-duplicate").length;
  assert.equal(replayAckCount, 2, "processed replay is acknowledged without redispatch");

  // If participant and stanza-level encrypted envelopes carry identical app payloads,
  // dispatch the logical message once and acknowledge the stanza once.
  const duplicateEnvelope = {
    tag: "message",
    attrs: { from: "987654321.17@msgr", id: "incoming-dual-envelope", t: "1700000011" },
    content: [
      { tag: "participants", attrs: {}, content: [{
        tag: "to", attrs: { jid: "123456789.42@msgr" }, content: [{
          tag: "enc", attrs: { type: "msg" }, content: Buffer.from("same-app-cipher")
        }]
      }] },
      { tag: "enc", attrs: { type: "msg" }, content: Buffer.from("same-app-cipher") }
    ]
  };
  const receivedBeforeDual = received.length;
  socket.emit(duplicateEnvelope);
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(received.length, receivedBeforeDual + 1, "identical participant and main app payloads are deduplicated");

  // Do not emit a participant payload if a second envelope in the same stanza fails to decrypt.
  const failedDualEnvelope = {
    tag: "message",
    attrs: { from: "987654321.17@msgr", id: "incoming-failed-dual", t: "1700000012" },
    content: [
      { tag: "participants", attrs: {}, content: [{
        tag: "to", attrs: { jid: "123456789.42@msgr" }, content: [{
          tag: "enc", attrs: { type: "msg" }, content: Buffer.from("participant-cipher")
        }]
      }] },
      { tag: "enc", attrs: { type: "msg" }, content: Buffer.from("main-cipher") }
    ]
  };
  const receivedBeforeFailedDual = received.length;
  decryptCallCount = 0;
  failDecryptAtCall = 2;
  socket.emit(failedDualEnvelope);
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(received.length, receivedBeforeFailedDual, "partial participant payload is not dispatched before the whole stanza validates");
  failDecryptAtCall = 0;
  decryptCallCount = 0;
  socket.emit(failedDualEnvelope);
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(received.length, receivedBeforeFailedDual + 1, "retry after a decrypt failure dispatches the message once");

  // Once dispatched, an ACK transport failure must not make the bot process the same DM again.
  incomingTransport = textTransport("ack retry message");
  const ackRetryStanza = {
    tag: "message",
    attrs: { from: "987654321.17@msgr", id: "incoming-ack-retry", t: "1700000013" },
    content: [{ tag: "participants", attrs: {}, content: [{
      tag: "to", attrs: { jid: "123456789.42@msgr" }, content: [{
        tag: "enc", attrs: { type: "msg" }, content: Buffer.from("ack-retry-cipher")
      }]
    }] }]
  };
  const receivedBeforeAckRetry = received.length;
  socket.failNextAck = true;
  socket.emit(ackRetryStanza);
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(received.length, receivedBeforeAckRetry + 1);
  socket.emit(ackRetryStanza);
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(received.length, receivedBeforeAckRetry + 1, "ACK retry does not dispatch the already-processed message again");

  // Native Messenger media is uploaded once, then Signal-fanned out to peer and self devices.
  const originalFetch = global.fetch;
  let mediaUploads = 0;
  global.fetch = async (url, options) => {
    if (!String(url).includes("/wa-msgr/mms/")) throw new Error("unexpected fetch URL " + url);
    mediaUploads++;
    assert.notDeepEqual(Buffer.from(options.body), Buffer.from("media-payload"), "only ciphertext + MAC are uploaded");
    return { ok: true, json: async () => ({ direct_path: "/v/t59.2708-21/native-media", object_id: "native-object" }) };
  };
  try {
    socket.remoteDeviceIds = [17, 18];
    encryptedForDevices.length = 0;
    const directMediaResult = await service.sendDirectMedia("987654321", Buffer.from("media-payload"), { fileName: "fixture.bin", contentType: "application/octet-stream" });
    assert.ok(directMediaResult.messageId);
    assert.equal(mediaUploads, 1);
    assert.deepEqual([...new Set(encryptedForDevices)].sort(), [17, 18, 43]);
    const nativeDirect = socket.frames.map((frame) => fca.decodeMessengerNode(frame)).find((node) => node.tag === "message" && node.attrs.id === directMediaResult.messageId);
    assert.equal(nativeDirect.content.find((item) => item.tag === "participants").content.length, 3);

    const groupMediaResult = await service.sendGroupMedia("123-456@g.us", Buffer.from("group-media-payload"), { fileName: "clip.mp4", contentType: "video/mp4", seconds: 4 });
    assert.ok(groupMediaResult.messageId);
    assert.equal(mediaUploads, 2);
    const nativeGroup = socket.frames.map((frame) => fca.decodeMessengerNode(frame)).find((node) => node.tag === "message" && node.attrs.id === groupMediaResult.messageId);
    assert.equal(nativeGroup.content.find((item) => item.tag === "enc").attrs.type, "skmsg");
  } finally {
    global.fetch = originalFetch;
  }

  // Native Messenger media protobufs are surfaced as typed media events.
  const directMediaEvents = [];
  const groupMediaEvents = [];
  service.on("direct_media", (event) => directMediaEvents.push(event));
  service.on("group_media", (event) => groupMediaEvents.push(event));
  const samplePlaintext = Buffer.from("received media");
  const sampleEncrypted = fca.encryptMessengerMedia(samplePlaintext, "image");
  const sampleFields = { ...sampleEncrypted.fields, directPath: "/v/t59.2708-21/incoming", mimeType: "image/png" };
  const originalDownloadFetch = global.fetch;
  global.fetch = async (url) => {
    assert.match(String(url), /^https:\/\/rupload\.facebook\.com\/v\/t59/);
    return { ok: true, arrayBuffer: async () => sampleEncrypted.uploadBytes };
  };
  try {
    assert.deepEqual(await service.downloadMessengerMedia(sampleFields), samplePlaintext);
  } finally {
    global.fetch = originalDownloadFetch;
  }
  const sampleApp = fca.buildMessengerMediaApplication(sampleFields).messageApp;
  incomingTransport = applicationTransport(sampleApp);
  socket.emit({
    tag: "message", attrs: { from: "987654321.17@msgr", id: "incoming-direct-media", t: "1700000002" },
    content: [{ tag: "participants", attrs: {}, content: [{
      tag: "to", attrs: { jid: "123456789.42@msgr" }, content: [{
        tag: "enc", attrs: { type: "msg" }, content: Buffer.from("direct-media-cipher")
      }]
    }] }]
  });
  incomingTransport = applicationTransport(sampleApp);
  socket.emit({
    tag: "message", attrs: { from: "123-456@g.us", participant: "987654321.17@msgr", id: "incoming-group-media", t: "1700000003" },
    content: [{ tag: "enc", attrs: { type: "skmsg" }, content: Buffer.from("group-media-cipher") }]
  });
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(directMediaEvents.length, 1);
  assert.equal(directMediaEvents[0].media.kind, "image");
  assert.equal(directMediaEvents[0].media.mediaKey.length, 32);
  assert.equal(directMediaEvents[0].sender.deviceId, 17);
  assert.equal(groupMediaEvents.length, 1);
  assert.equal(groupMediaEvents[0].media.kind, "image");
  assert.equal(groupMediaEvents[0].groupId, "123-456@g.us");

  service.close();

  // Direct messaging must remain available when the optional Sender-Key getter fails,
  // including when a persisted group-membership snapshot exists.
  const dmOnlySocket = new FakeSocket();
  const dmOnlyRuntime = {
    ...runtime,
    store: {
      ...runtime.store,
      getGroupMembershipSnapshot: () => ["stale-group-device"],
      listGroupMembershipSnapshots: () => [{ groupId: "123-456@g.us", members: ["stale-group-device"] }]
    }
  };
  Object.defineProperty(dmOnlyRuntime, "groups", {
    enumerable: true,
    get() { throw new Error("compatible libsignal Sender-Key API is unavailable"); }
  });
  const dmOnlyService = new fca.MessengerE2EEService({
    accountId: "123456789", localDeviceId: 42, runtime: dmOnlyRuntime, socket: dmOnlySocket,
    signal: { CiphertextMessageType: { PreKey: 3, Whisper: 2 } }
  });
  await dmOnlyService.ready;
  const dmOnlySentId = await dmOnlyService.sendDirectText("987654321", "direct without group APIs");
  assert.ok(dmOnlySocket.frames.map((frame) => fca.decodeMessengerNode(frame))
    .some((node) => node.tag === "message" && node.attrs.id === dmOnlySentId),
  "direct send remains encrypted and available without group APIs");

  const dmOnlyReceived = [];
  dmOnlyService.on("message", (message) => dmOnlyReceived.push(message));
  incomingTransport = textTransport("direct inbound without group APIs", true);
  dmOnlySocket.emit({
    tag: "message",
    attrs: { from: "987654321.17@msgr", id: "incoming-dm-only", t: "1700000020" },
    content: [{ tag: "participants", attrs: {}, content: [{
      tag: "to", attrs: { jid: "123456789.42@msgr" }, content: [{
        tag: "enc", attrs: { type: "msg" }, content: Buffer.from("dm-only-cipher")
      }]
    }] }]
  });
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(dmOnlyReceived.length, 1, "direct inbound decrypt and callback work without group APIs");
  assert.equal(dmOnlyReceived[0].text, "direct inbound without group APIs");
  await assert.rejects(dmOnlyService.sendGroupText("123-456@g.us", "group unsupported"),
    /Messenger E2EE group operations are unavailable/,
  "group-only operations fail with an explicit capability error");
  dmOnlyService.close();

  // Runtime inbox failures must expose a sanitized reason in the stage diagnostic.
  const diagnosticSocket = new FakeSocket();
  const diagnosticService = new fca.MessengerE2EEService({
    accountId: "123456789", localDeviceId: 42, runtime, socket: diagnosticSocket,
    signal: { CiphertextMessageType: { PreKey: 3, Whisper: 2 } }
  });
  await diagnosticService.ready;
  const inboxDiagnostics = [];
  diagnosticService.on("inbox_diagnostic", (item) => inboxDiagnostics.push(item));
  diagnosticSocket.emit({
    tag: "message", attrs: { from: "123456789@not-msgr", id: "invalid-sender-fixture" }, content: []
  });
  await new Promise((resolve) => setImmediate(resolve));
  const failureDiagnostic = inboxDiagnostics.find((item) => item.stage.startsWith("E2EE_NODE_PROCESSING_FAILED:"));
  assert.ok(failureDiagnostic, "failed inbound node includes its underlying error in the diagnostic stage");
  assert.ok(failureDiagnostic.stage.includes("Unsupported E2EE sender JID [redacted-id]@not-msgr"));
  assert.doesNotMatch(failureDiagnostic.stage, /123456789/, "diagnostic redacts numeric account identifiers");
  diagnosticService.close();

  console.log("Messenger direct/group send, receive, and media fanout fixtures passed");
})().catch((error) => { console.error(error); process.exitCode = 1; });
