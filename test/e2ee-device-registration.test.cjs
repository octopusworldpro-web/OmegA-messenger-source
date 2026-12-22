"use strict";
const assert = require("node:assert/strict");
const fca = require("../dist/index.js");

(async () => {
  const calls = [];
  let persistedDevice;
  const privateKey = {
    sign: (bytes) => Buffer.from("signed:").toString("utf8") && Buffer.from(bytes).subarray(0, 16)
  };
  const options = {
    fbid: "123456789",
    fbCat: Buffer.from([0xff, 0xfe, 0xfd]).toString("base64"),
    appId: "219994525426954",
    cookies: "c_user=123456789; xs=test",
    userAgent: "test-agent",
    deviceId: "11111111-2222-4333-8444-555555555555",
    signedPreKeyId: 1,
    signal: { PrivateKey: { deserialize: () => privateKey } },
    store: {
      getRegistrationId: () => 4567,
      getDeviceRecord: () => persistedDevice,
      setDeviceRecord: async (record) => { persistedDevice = record; calls.push({ persisted: record }); },
      getIdentityKeyPair: () => ({
        publicKey: Buffer.concat([Buffer.from([5]), Buffer.alloc(32, 1)]).toString("base64"),
        privateKey: Buffer.alloc(32, 2).toString("base64")
      }),
      loadSignedPreKey: (id) => id === 1 ? {
        keyId: 1,
        publicKey: Buffer.concat([Buffer.from([5]), Buffer.alloc(32, 3)]).toString("base64"),
        privateKey: Buffer.alloc(32, 4).toString("base64"),
        signature: Buffer.alloc(64, 5).toString("base64"),
        createdAt: 1700000000
      } : undefined
    },
    now: () => 1700000000000,
    fetch: async (url, init) => {
      calls.push({ url, body: init.body });
      assert.ok(url.endsWith("fb_register_v2"), "registration must use only the direct fb_register_v2 endpoint");
      return { ok: true, json: async () => ({ status: 200, wa_device_id: 42 }) };
    }
  };
  const result = await fca.registerFacebookE2EEDevice(options);
  assert.equal(result.waDeviceId, 42);
  assert.equal(result.icdcSequence, 0);
  assert.equal(result.deviceId, options.deviceId);
  assert.equal(calls.filter((call) => call.url).length, 1);
  assert.equal(calls.find((call) => call.persisted)?.persisted.waDeviceId, 42);
  assert.match(calls[0].url, /fb_register_v2$/);
  const registrationForm = new URLSearchParams(calls[0].body);
  assert.ok(registrationForm.has("e_ident"));
  assert.ok(!registrationForm.has("icdc_list"));
  assert.ok(!registrationForm.has("icdc_ts"));
  assert.ok(!registrationForm.has("icdc_seq"));
  assert.ok(!registrationForm.has("ihash"));
  assert.equal(new URLSearchParams(calls[0].body).get("fb_cat"), Buffer.from([0xff, 0xfe, 0xfd]).toString("base64"));
  const repeat = await fca.registerFacebookE2EEDevice({
    ...options,
    fetch: async () => { throw new Error("registered device must not register again"); }
  });
  assert.deepEqual(repeat, result);
  assert.equal(calls.filter((call) => call.url).length, 1);
  await assert.rejects(
    fca.registerFacebookE2EEDevice({ ...options, force: true, fetch: async () => ({ ok: true, json: async () => ({ status: 403 }) }) }),
    /rejected E2EE device registration/
  );
  await assert.rejects(
    fca.registerFacebookE2EEDevice({
      ...options,
      force: true,
      fetch: async () => ({
        ok: false,
        status: 414,
        url: "https://reg-e2ee.facebook.com/v2/fb_register_v2?private=must-not-leak",
        redirected: true,
        headers: { get: (name) => {
          if (name.toLowerCase() === "location") return "https://www.facebook.com/login/?token=must-not-leak";
          if (name.toLowerCase() === "content-type") return "application/json";
          return null;
        } },
        text: async () => JSON.stringify({
          error_code: 190,
          error_description: "private CAT must-not-leak and cookie must-not-leak",
          access_token: "must-not-leak"
        })
      })
    }),
    (error) => {
      assert.match(error.message, /HTTP 414/);
      assert.ok(/responseBodyBytes=\d+/.test(error.message));
      assert.ok(error.message.includes("location=https://www.facebook.com/login"));
      assert.ok(error.message.includes("responseCode=190"));
      assert.ok(error.message.includes("responseKeys=access_token,error_code,error_description"));
      assert.ok(error.message.includes("contentType=application/json"));
      assert.doesNotMatch(error.message, /must-not-leak|private=|token=|access_token=[^,;)]*/);
      return true;
    }
  );
  console.log("Facebook E2EE device registration tests passed");
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
