'use strict';

const fs = require('node:fs');
const net = require('node:net');
const crypto = require('node:crypto');
const path = require('node:path');
const runtimeDirectory = process.env.OMEGA_RUNTIME_ROOT || process.cwd();
try { process.chdir(runtimeDirectory); } catch { }
// node-gyp-build normally detects Linux; explicitly select Android for the mobile Node runtime.
if (process.versions.mobile) {
  process.env.npm_config_platform = 'android';
  process.env.npm_config_arch = process.arch;
}
// This runtime is a user-operated Messenger client, not a bot host.
process.env.OMEGA_MESSENGER_ANDROID = '1';
const { loginAsync, listenMqtt, ensureDatabaseReady } = require('./omega-fca.cjs');
const statusPath = process.env.OMEGA_RUNTIME_STATUS_PATH;
if (!statusPath) throw new Error('OMEGA_RUNTIME_STATUS_PATH was not provided by Android');

const bridgeToken = crypto.randomBytes(32).toString('hex');
const events = [];
const eventWaiters = new Set();
// Event IDs are scoped to one bridge stream; Android persists its cursor only with this epoch.
let eventStreamId = crypto.randomUUID();
// Cache sender profile enrichment so each conversation refresh does not issue
// another profile request for the same people.
const senderProfileCache = new Map();
const SENDER_PROFILE_TTL_MS = 15 * 60 * 1000;
let eventSequence = 0;
let activeContext = null;
let sessionInvalidQueued = false;
let uploadProgress = null;
let uploadAbortController = null;
let mqttListener = null;

function safeValue(value) {
  return JSON.parse(JSON.stringify(value, (key, item) => {
    if (/^(?:cookie|cookies|appstate|password|passwd|access[_-]?token|refresh[_-]?token|fb_dtsg|authorization|token|bridgetoken|session|c_user|xs|fr|datr)$/i.test(key)) return undefined;
    if (typeof item === 'bigint') return item.toString();
    if (Buffer.isBuffer(item)) return { type: 'Buffer', base64: item.toString('base64') };
    if (item && item.type === 'Buffer' && Array.isArray(item.data)) {
      return { type: 'Buffer', base64: Buffer.from(item.data).toString('base64') };
    }
    return item;
  }));
}

function safeError(error) {
  const safeFields = [
    'message', 'error', 'error_description', 'error_user_msg',
    'errorSummary', 'errorTitle', 'description', 'code',
    'error_code', 'error_subcode', 'status', 'type', 'fbtrace_id'
  ];
  const collect = (value, depth = 0) => {
    if (depth > 3 || value == null) return value == null ? undefined : String(value);
    if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') return value;
    if (value instanceof Error) {
      const result = { name: value.name, message: value.message };
      for (const key of ['code', 'status', 'cause']) {
        if (value[key] != null) result[key] = collect(value[key], depth + 1);
      }
      return result;
    }
    if (typeof value !== 'object') return String(value);
    const result = {};
    for (const key of safeFields) {
      if (Object.prototype.hasOwnProperty.call(value, key) && value[key] != null) {
        result[key] = collect(value[key], depth + 1);
      }
    }
    if (Object.keys(result).length) return result;
    return Object.prototype.toString.call(value);
  };
  let message;
  try {
    const details = collect(error);
    message = typeof details === 'string' ? details : JSON.stringify(details);
  } catch {
    message = error && typeof error.message === 'string' ? error.message : 'Unknown FCA error';
  }
  return message
    .replace(/[\r\n\t]+/g, ' ')
    .replace(/(c_user|xs|fr|datr|sb|wd)=([^;\s&]+)/gi, '$1=[redacted]')
    .replace(/(password|passwd|pass|cookie|appstate|access[_-]?token|refresh[_-]?token|fb_dtsg|authorization|bridgeToken|session)=([^;\s&]+)/gi, '$1=[redacted]')
    .replace(/Bearer\s+[^\s,;]+/gi, 'Bearer [redacted]')
    .slice(0, 1000);
}

function enqueueEvent(event) {
  try {
    events.push({ id: ++eventSequence, event: safeValue(event) });
  } catch {
    events.push({ id: ++eventSequence, event: { type: 'error', message: 'An event could not be serialized' } });
  }
  if (events.length > 500) events.splice(0, events.length - 500);
  for (const wake of [...eventWaiters]) wake();
}

function resetEventStream() {
  events.length = 0;
  eventSequence = 0;
  eventStreamId = crypto.randomUUID();
  // Release any long-poll started by the previous session before a new
  // account begins using the same Android bridge.
  for (const wake of [...eventWaiters]) wake();
}

function requireContext() {
  if (!activeContext || !activeContext.api) throw new Error('Not logged in');
  return activeContext;
}

async function closeCurrentSession() {
  if (mqttListener) {
    try {
      if (typeof mqttListener.stopListeningAsync === 'function') {
        await mqttListener.stopListeningAsync();
      } else if (typeof mqttListener.stopListening === 'function') {
        await new Promise((resolve) => mqttListener.stopListening(resolve));
      } else if (typeof mqttListener.stop === 'function') {
        await mqttListener.stop();
      }
    } catch { }
  }
  mqttListener = null;
  if (activeContext && activeContext.mqttClient && typeof activeContext.mqttClient.end === 'function') {
    try { activeContext.mqttClient.end(true); } catch { }
  }
  activeContext = null;
}

async function handle(method, payload) {
  switch (method) {
    case 'health':
      return {
        state: 'ready',
        eventStreamId,
        node: process.version,
        mobile: process.versions.mobile || null,
        napi: process.versions.napi || null,
        platform: process.platform,
        arch: process.arch,
        sqlite: (() => {
          try { return typeof require('node:sqlite').DatabaseSync === 'function'; }
          catch { return false; }
        })(),
        signal: (() => {
          try {
            const modulePath = require.resolve('@signalapp/libsignal-client');
            const signal = require('@signalapp/libsignal-client');
            return {
              available: Boolean(signal && typeof signal.PrivateKey?.generate === 'function'),
              modulePath,
              platform: process.platform,
              arch: process.arch
            };
          } catch (error) {
            return {
              available: false,
              reason: safeError(error),
              platform: process.platform,
              arch: process.arch
            };
          }
        })()
      };

    case 'login': {
      await closeCurrentSession();
      resetEventStream();
      sessionInvalidQueued = false;
      const appState = payload.appState == null ? null : payload.appState;
      const cookie = String(payload.cookie || '').trim();
      const hasAppState = Array.isArray(appState) || (typeof appState === 'string' && appState.trim().startsWith('['));
      if (!hasAppState && (!cookie || cookie.length > 1_000_000)) {
        throw new Error('A Facebook AppState array or session cookie is required');
      }
      if (hasAppState && typeof appState === 'string' && appState.length > 1_000_000) {
        throw new Error('Facebook AppState is too large');
      }
      // Keep authentication independent from the realtime WebSocket startup.
      // On Android, the MQTT transport can fail before its socket is created;
      // that must not turn a valid FCA cookie login into a failed login.
      const context = await loginAsync(hasAppState ? { appState } : { Cookie: cookie }, {
        selfListen: false,
        selfListenEvent: false,
        listenEvents: true,
        listenTyping: false,
        updatePresence: true,
        autoMarkRead: false,
        autoMarkDelivery: false,
        autoReconnect: false,
        online: false,
        emitReady: false,
        e2ee: { enabled: false }
      });
      const api = context.api;
      const userId = String(
        (typeof api.getCurrentUserID === 'function' ? api.getCurrentUserID() : '') ||
        context.userID || context.fbid || ''
      );
      // The FCA context cookieString is the original login snapshot. Prefer the
      // live cookie jar because Facebook may rotate session cookies during use.
      const returnedCookie = String(
        (typeof api.getCookies === 'function' ? api.getCookies() : '') ||
        context.cookieString || ''
      );
      if (!userId) throw new Error('Facebook login returned no verified account ID');
      if (!returnedCookie) throw new Error('Facebook login succeeded but no reusable session cookie was returned');

      activeContext = context;
      const sessionEmitter = context._emitter;
      if (sessionEmitter && typeof sessionEmitter.on === 'function') {
        const reportInvalidSession = (reason) => {
          if (sessionInvalidQueued) return;
          sessionInvalidQueued = true;
          enqueueEvent({ type: 'session_invalid', reason: safeError(reason || 'Facebook session is no longer valid') });
        };
        sessionEmitter.on('checkpoint', (detail) => reportInvalidSession('Facebook checkpoint or security verification detected'));
        sessionEmitter.on('checkpoint_282', () => reportInvalidSession('Facebook checkpoint detected'));
        sessionEmitter.on('checkpoint_956', () => reportInvalidSession('Facebook checkpoint detected'));
        sessionEmitter.on('loginBlocked', () => reportInvalidSession('Facebook blocked this session'));
        sessionEmitter.on('autoLoginFailed', (detail) => {
          const failure = detail && detail.error ? detail.error : detail;
          const text = String(
            failure && (failure.message || failure.error || failure.code) || failure || ''
          ).toLowerCase();
          const transientNetworkFailure = [
            'enotfound', 'eai_again', 'unknownhost', 'getaddrinfo', 'dns',
            'econnreset', 'econnrefused', 'etimedout', 'timeout', 'timed out',
            'network', 'socket', 'unreachable', 'fetch failed', 'offline'
          ].some((marker) => text.includes(marker));
          if (transientNetworkFailure) {
            console.warn('[SESSION] Ignoring transient auto-login network failure; saved session retained.');
            return;
          }
          reportInvalidSession(failure || 'Facebook session expired');
        });
      }

      // Authentication and identity are now verified. Enable realtime only
      // after login, so a transport startup error cannot block account access.
      const runtimeOptions = context.globalOptions || context.options;
      if (runtimeOptions && typeof runtimeOptions === 'object') {
        Object.assign(runtimeOptions, {
          selfListen: true,
          selfListenEvent: true,
          listenEvents: true,
          listenTyping: true,
          updatePresence: true,
          autoReconnect: true,
          online: false,
          emitReady: true
        });
      }
      try {
        mqttListener = listenMqtt(context, (event) => enqueueEvent(event));
      } catch (error) {
        enqueueEvent({ type: 'error', message: 'Realtime listener could not start: ' + safeError(error) });
      }
      return { userId, cookie: returnedCookie };
    }

    case 'validateSession': {
      const api = requireContext().api;
      if (typeof api.getThreadList !== 'function') throw new Error('Facebook session validation is unavailable');
      await api.getThreadList(1, null, ['INBOX']);
      return { valid: true, userId: String(api.getCurrentUserID ? api.getCurrentUserID() : activeContext.userID || '') };
    }

    case 'sessionStatus': {
      if (!activeContext || !activeContext.api) return { userId: '', cookie: '' };
      const api = activeContext.api;
      const userId = String(
        (typeof api.getCurrentUserID === 'function' ? api.getCurrentUserID() : '') ||
        activeContext.userID || activeContext.fbid || ''
      );
      // Return the current FCA cookie jar, not the potentially stale login snapshot.
      const cookie = String(
        (typeof api.getCookies === 'function' ? api.getCookies() : '') ||
        activeContext.cookieString || ''
      );
      return { userId, cookie };
    }

    case 'threadMuteSnapshot': {
      const api = requireContext().api;
      if (typeof api.getThreadList !== 'function') {
        throw new Error('Messenger conversation mute metadata is unavailable');
      }
      // This is a fresh server-backed page, not the Android disk snapshot.
      const threads = await api.getThreadList(24, null, ['INBOX']);
      return { threads: safeValue(Array.isArray(threads) ? threads : []) };
    }

    case 'threadMuteStatus': {
      const api = requireContext().api;
      if (typeof api.getThreadInfo !== 'function') {
        throw new Error('Messenger conversation mute lookup is unavailable');
      }
      const ids = [...new Set((Array.isArray(payload.threadIds) ? payload.threadIds : [])
        .map((id) => String(id || '').trim())
        .filter((id) => /^\d{1,30}$/.test(id)))].slice(0, 40);
      if (!ids.length) return { threads: {} };
      const threads = await api.getThreadInfo(ids);
      return { threads: safeValue(threads && typeof threads === 'object' ? threads : {}) };
    }

    case 'threads': {
      const api = requireContext().api;
      const limit = Math.min(200, Math.max(1, Number(payload.limit) || 40));
      const folder = String(payload.folder || 'INBOX').toUpperCase();
      const allowedFolders = new Set(['INBOX', 'ARCHIVED', 'PENDING', 'OTHER']);
      if (!allowedFolders.has(folder)) throw new Error('Unsupported conversation folder');
      const requestedBefore = Number(payload.before);
      const before = Number.isSafeInteger(requestedBefore) && requestedBefore > 0 ? requestedBefore : null;

      // One adaptive page per request. Android requests another page only as
      // the user scrolls; this endpoint never walks the entire conversation list.
      const page = await api.getThreadList(limit, before, [folder]);
      const rows = Array.isArray(page) ? page : [];
      const last = rows[rows.length - 1];
      const nextBefore = [
        last && last.timestamp,
        last && last.updatedTime,
        last && last.updated_time_precise,
        last && last.lastMessageTimestamp,
        last && last.lastMessageTime
      ].map((value) => Number(value)).find((value) => Number.isSafeInteger(value) && value > 0) || null;
      const hasMore = rows.length > 0 && nextBefore != null &&
        (before == null || nextBefore < before);
      return {
        folder,
        threads: safeValue(rows),
        pages: rows.length > 0 ? 1 : 0,
        nextCursor: hasMore ? nextBefore : null,
        hasMore
      };
    }

    case 'userInfo': {
      const api = requireContext().api;
      if (typeof api.getUserInfo !== 'function') return { users: {} };
      const ids = [...new Set((Array.isArray(payload.userIds) ? payload.userIds : [])
        .map((id) => String(id || '').trim())
        .filter((id) => /^\d{1,30}$/.test(id)))].slice(0, 200);
      if (!ids.length) return { users: {} };
      const now = Date.now();
      const missing = ids.filter((id) => {
        const cached = senderProfileCache.get(id);
        if (cached && cached.expiresAt > now && (cached.name || cached.photo)) return false;
        if (cached) senderProfileCache.delete(id);
        return true;
      });
      if (missing.length) {
        try {
          const fetched = await api.getUserInfo(missing);
          for (const id of missing) {
            const user = fetched && fetched[id];
            if (!user) continue;
            senderProfileCache.set(id, {
              name: user.name || user.fullName || user.firstName || '',
              photo: user.thumbSrc || user.profileUrl || user.profilePicture || '',
              expiresAt: now + SENDER_PROFILE_TTL_MS
            });
          }
        } catch {
          // Profile metadata is optional; never make encrypted inbox loading depend on it.
        }
      }
      const users = {};
      for (const id of ids) {
        const cached = senderProfileCache.get(id);
        if (!cached || cached.expiresAt <= Date.now()) continue;
        users[id] = {
          name: cached.name || '',
          thumbSrc: cached.photo || '',
          profileUrl: cached.photo || ''
        };
      }
      return { users: safeValue(users) };
    }

    case 'searchThreads': {
      const api = requireContext().api;
      const query = String(payload.query || '').trim();
      if (!query) return { threads: [] };
      if (typeof api.searchForThread !== 'function') throw new Error('Conversation search is not available');
      const threads = await api.searchForThread(query);
      return { threads: safeValue(Array.isArray(threads) ? threads : []) };
    }
    case 'messages': {
      const api = requireContext().api;
      const threadId = String(payload.threadId || '').trim();
      if (!threadId) throw new Error('threadId is required');
      const limit = Math.min(100, Math.max(1, Number(payload.limit) || 40));
      const timestamp = payload.before == null ? null : Number(payload.before);
      const messages = await api.getThreadHistory(threadId, limit, timestamp);
      const rows = Array.isArray(messages) ? messages : [];
      // The FCA history endpoint may return fewer than requested even when
      // older messages exist. Keep pagination scroll-driven: Android sends
      // the next request with the oldest merged message as its cursor.
      // Any non-empty page can have an older page; Android stops safely when
      // a subsequent page is empty or adds no new message IDs.
      const senderIds = [...new Set(rows.map((message) => String(message && message.senderID || '')).filter(Boolean))];
      const now = Date.now();
      const missingSenderIds = senderIds.filter((id) => {
        const cached = senderProfileCache.get(id);
        if (cached && cached.expiresAt > now) return false;
        if (cached) senderProfileCache.delete(id);
        return true;
      });
      if (missingSenderIds.length && typeof api.getUserInfo === 'function') {
        try {
          const users = await api.getUserInfo(missingSenderIds);
          for (const id of missingSenderIds) {
            const user = users && users[id];
            if (!user) continue;
            senderProfileCache.set(id, {
              name: user.name || user.fullName || user.firstName || '',
              photo: user.thumbSrc || user.profileUrl || '',
              expiresAt: now + SENDER_PROFILE_TTL_MS
            });
          }
        } catch {
          // Keep message history available even if optional sender profile enrichment fails.
        }
      }
      for (const message of rows) {
        const cached = senderProfileCache.get(String(message.senderID || ''));
        if (!cached || cached.expiresAt <= Date.now()) continue;
        if (!message.senderName) message.senderName = cached.name || 'Facebook user';
        if (!message.senderPhoto) message.senderPhoto = cached.photo;
      }
      const timestampOf = (message) => {
        for (const key of ['timestampMs', 'timestamp_ms', 'timestamp_precise', 'timestamp', 'sentAt', 'createdAt']) {
          const value = Number(message && message[key]);
          if (Number.isFinite(value) && value > 0) return value < 1_000_000_000_000 ? value * 1000 : value;
        }
        return 0;
      };
      const orderedRows = rows.slice().sort((left, right) => {
        const a = timestampOf(left), b = timestampOf(right);
        return a && b ? a - b : 0;
      });
      const hasMore = orderedRows.length > 0;
      return { messages: safeValue(orderedRows), hasMore, pages: hasMore ? 1 : 0 };
    }
