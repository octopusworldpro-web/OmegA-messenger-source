"use strict";

const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const {
  createSessionGuard,
  createEmitAuth,
  createGetSeqID,
  getFacebookAuthFailureReason,
  getMqttReconnectDelay,
  isDefinitiveFacebookAuthError,
  isMqttCycleSafe,
  parseMqttJsonPayload,
  disposePreviousMqttClient,
  isValidSessionUserId,
  normalizeMqttSequenceId
} = require("../dist/index.js");

async function main() {
  assert.equal(getMqttReconnectDelay({ attempt: 1, baseDelayMs: 100, maxDelayMs: 1000 }), 100);
  assert.equal(getMqttReconnectDelay({ attempt: 3, baseDelayMs: 100, maxDelayMs: 1000 }), 400);
  assert.equal(getMqttReconnectDelay({ attempt: 9, baseDelayMs: 100, maxDelayMs: 1000 }), 1000);
  assert.equal(getMqttReconnectDelay({ attempt: 1, baseDelayMs: 100, jitterMs: 400, random: 0.5 }), 300);
  assert.equal(isMqttCycleSafe({ connected: true }), true);
  let sessionGuardStops = 0;
  let authEvent = null;
  let authLog = [];
  const pendingSeqRetry = setTimeout(() => {}, 60000);
  pendingSeqRetry.unref();
  const authContext = {
    loggedIn: true,
    _getSeqRetryTimer: pendingSeqRetry,
    _getSeqRetryAttempts: 4
  };
  const emitAuth = createEmitAuth({
    logger: (message, type) => authLog.push({ message, type })
  });
  emitAuth(
    authContext,
    { stopSessionGuard() { sessionGuardStops += 1; } },
    (error) => { authEvent = error; },
    "not_logged_in",
    "Not logged in"
  );
  assert.equal(sessionGuardStops, 1);
  assert.equal(authContext._getSeqRetryTimer, null);
  assert.equal(authContext._getSeqRetryAttempts, 0);
  assert.equal(authContext.loggedIn, false);
  assert.equal(authEvent.type, "account_inactive");
  assert.equal(isDefinitiveFacebookAuthError("Not logged in"), true);
  assert.equal(isDefinitiveFacebookAuthError("not_logged_in"), true);
  assert.equal(isDefinitiveFacebookAuthError("login_blocked"), true);
  assert.equal(isDefinitiveFacebookAuthError("account_inactive"), true);
  assert.equal(getFacebookAuthFailureReason("login_blocked"), "login_blocked");
  assert.equal(getFacebookAuthFailureReason("account_inactive"), "account_inactive");
  assert.equal(getFacebookAuthFailureReason("not_logged_in"), "not_logged_in");
  assert.equal(getFacebookAuthFailureReason("HTTP 403 Forbidden"), "auth_error");
  let sequenceAuthEvents = 0;
  const getSeqID = createGetSeqID({
    listenMqtt() {},
    logger() {},
    emitAuth() { sequenceAuthEvents += 1; }
  });
  const transientContext = {
    _stopRequested: false,
    _ending: false,
    jar: {},
    globalOptions: {}
  };
  await assert.rejects(
    getSeqID(
      { post: () => Promise.reject(new Error("socket hang up")) },
      {},
      transientContext,
      () => {},
      {}
    ),
    /socket hang up/
  );
  assert.equal(sequenceAuthEvents, 0);
  assert.equal(isDefinitiveFacebookAuthError("blocked the login"), true);
  assert.equal(isDefinitiveFacebookAuthError("HTTP 401 Unauthorized"), true);
  assert.equal(isDefinitiveFacebookAuthError({ code: 403 }), true);
  assert.equal(isDefinitiveFacebookAuthError("1357001 session expired"), true);
  for (const retryableError of [
    "Connection refused: Server unavailable",
    "socket hang up",
    "request timeout",
    "no sync_sequence_id found",
    "Unexpected response type: Object"
  ]) {
    assert.equal(isDefinitiveFacebookAuthError(retryableError), false, retryableError);
  }
  for (const unsafeState of [
    { connected: false },
    { connected: true, reconnectPending: true },
    { connected: true, getSeqRetryPending: true },
    { connected: true, getSeqInFlight: true },
    { connected: true, syncPending: true },
    { connected: true, reconnectAttempts: 1 },
    { connected: true, stopRequested: true },
    { connected: true, ending: true },
    { connected: true, cycling: true }
  ]) {
    assert.equal(isMqttCycleSafe(unsafeState), false, JSON.stringify(unsafeState));
  }
  assert.deepEqual(parseMqttJsonPayload(Buffer.from('{"type":"message"}')), { type: "message" });
  assert.equal(parseMqttJsonPayload("{broken"), null);
  assert.equal(parseMqttJsonPayload("[]"), null);

  assert.equal(isValidSessionUserId("123456"), true);
  assert.equal(isValidSessionUserId("0"), false);
  assert.equal(isValidSessionUserId("abc"), false);
  assert.equal(normalizeMqttSequenceId("12345"), 12345);
  assert.equal(normalizeMqttSequenceId(0), 0);
  assert.equal(normalizeMqttSequenceId(-1), null);
  assert.equal(normalizeMqttSequenceId("1.5"), null);
  assert.equal(normalizeMqttSequenceId(Number.MAX_SAFE_INTEGER + 1), null);

  let removed = 0;
  let ended = 0;
  const previous = {
    connected: false,
    removeAllListeners() { removed += 1; },
    end(force) { assert.equal(force, true); ended += 1; }
  };
  const context = { mqttClient: previous };
  assert.equal(disposePreviousMqttClient(context), true);
  assert.equal(removed, 1);
  assert.equal(ended, 1);
  assert.equal(context.mqttClient, undefined);
  assert.equal(disposePreviousMqttClient(context), false);

  const directory = fs.mkdtempSync(path.join(os.tmpdir(), "omega-session-"));
  const filePath = path.join(directory, "account.txt");
  const validState = [
    { key: "c_user", value: "123456789", domain: ".facebook.com" },
    { key: "xs", value: "session-token", domain: ".facebook.com" }
  ];
  let currentState = validState;
  const logs = [];
  const guard = createSessionGuard(filePath, "123456789", () => currentState, (message, type) => logs.push({ message, type }), {
    interval: 60000,
    debounce: 0
  });
  try {
    const saved = fs.readFileSync(filePath, "utf8");
    assert.deepEqual(JSON.parse(saved), validState);
    assert.equal(fs.statSync(filePath).mode & 0o777, 0o600);

    currentState = [
      { key: "c_user", value: "999999999", domain: ".facebook.com" },
      { key: "xs", value: "other-account", domain: ".facebook.com" }
    ];
    guard.saveNow();
    assert.equal(fs.readFileSync(filePath, "utf8"), saved);
    assert.ok(logs.some((entry) => /does not match/.test(entry.message)));

    guard.stop();
    currentState = validState.map((cookie) => ({ ...cookie, value: cookie.key === "xs" ? "after-stop" : cookie.value }));
    guard.saveNow();
    assert.equal(fs.readFileSync(filePath, "utf8"), saved);
  } finally {
    guard.stop();
    fs.rmSync(directory, { recursive: true, force: true });
  }

  console.log("Reconnect and session recovery tests passed.");
}

main().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
