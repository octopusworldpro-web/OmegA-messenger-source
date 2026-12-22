"use strict";
const assert = require("node:assert/strict");
const { Readable } = require("node:stream");
const { createE2EESendMessageRouter } = require("../dist/index.js");

(async () => {
  const legacyCalls = [];
  const directCalls = [];
  const mediaCalls = [];
  const send = createE2EESendMessageRouter(
    async (...args) => { legacyCalls.push(args); return { legacy: true }; },
    {
      isE2EEThread: (threadID) => threadID === "123456789",
      sendDirectText: async (peerID, text) => {
        directCalls.push({ peerID, text });
        return "e2ee-message-1";
      },
      sendDirectMedia: async (peerID, media, metadata) => {
        mediaCalls.push({ peerID, media: Buffer.from(media), metadata });
        return { messageId: "e2ee-media-" + mediaCalls.length };
      }
    }
  );

  const legacyResult = await send("ordinary", "987654321");
  assert.deepEqual(legacyResult, { legacy: true });
  assert.equal(legacyCalls.length, 1, "non-E2EE messages retain the legacy MQTT path");

  const directResult = await send("!ping", "123456789");
  assert.deepEqual(directResult, {
    body: "!ping", messageID: "e2ee-message-1", threadID: "123456789", isE2EE: true
  });
  assert.deepEqual(directCalls, [{ peerID: "123456789", text: "!ping" }]);

  let callbackResult;
  const objectResult = await send({ body: "hello" }, "123456789", (_error, result) => {
    callbackResult = result;
  });
  assert.equal(objectResult.messageID, "e2ee-message-1");
  assert.equal(callbackResult.isE2EE, true, "Node-style callbacks receive the encrypted send result");

  const metadataResult = await send({
    body: "hello with empty metadata",
    mentions: {},
    attachment: null,
    emoji: ""
  }, "123456789");
  assert.equal(metadataResult.body, "hello with empty metadata");
  assert.equal(directCalls.at(-1).text, "hello with empty metadata");

  const imageStream = Readable.from([Buffer.from("image-"), Buffer.from("bytes")]);
  imageStream.path = "/tmp/photo.jpg";
  imageStream.mimeType = "image/jpeg";
  const mediaResult = await send({ body: "photo caption", attachment: imageStream }, "123456789");
  assert.deepEqual(mediaResult, {
    body: "photo caption", messageID: "e2ee-media-1", threadID: "123456789", isE2EE: true
  });
  assert.equal(mediaCalls[0].media.toString(), "image-bytes");
  assert.equal(mediaCalls[0].metadata.fileName, "photo.jpg");
  assert.equal(mediaCalls[0].metadata.contentType, "image/jpeg");
  assert.equal(mediaCalls[0].metadata.caption, "photo caption");

  const multiResult = await send({
    attachment: [Buffer.from("one"), { buffer: Buffer.from("two"), filename: "clip.mp4", contentType: "video/mp4" }]
  }, "123456789");
  assert.equal(multiResult.messageID, "e2ee-media-3");
  assert.equal(mediaCalls[1].media.toString(), "one");
  assert.equal(mediaCalls[2].media.toString(), "two");
  assert.equal(mediaCalls[2].metadata.contentType, "video/mp4");
  assert.equal(mediaCalls[2].metadata.caption, undefined);

  await assert.rejects(
    send({ body: "photo", attachment: Buffer.from("x") }, "123456789", undefined, "reply-id"),
    /media replies are not supported/
  );
  await assert.rejects(
    send({ body: "photo", attachment: ["upload", "123"] }, "123456789"),
    /original media bytes/
  );
  await assert.rejects(
    send({ body: "photo", attachment: Buffer.from("x"), mentions: [{ id: "1", tag: "@x" }] }, "123456789"),
    /unsupported metadata/
  );
  assert.equal(legacyCalls.length, 1, "unsupported E2EE payloads must never fall back to MQTT");

  let callbackError;
  const failingSend = createE2EESendMessageRouter(
    async () => { throw new Error("legacy path must not run"); },
    {
      isE2EEThread: () => true,
      sendDirectText: async () => { throw new Error("encrypted transport unavailable"); }
    }
  );
  await assert.rejects(
    failingSend("!ping", "123456789", (error) => { callbackError = error; }),
    /encrypted transport unavailable/
  );
  assert.match(callbackError.message, /encrypted transport unavailable/);
  console.log("E2EE send routing tests passed");
})().catch((error) => { console.error(error); process.exitCode = 1; });
