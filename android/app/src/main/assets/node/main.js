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
      // Fetch one extra row so Android can distinguish a genuinely exhausted
      // history from a server-capped short page. The extra row is trimmed after
      // ordering, keeping the newest window for the requested cursor.
      const timestampOf = (message) => {
        for (const key of ['timestampMs', 'timestamp_ms', 'timestamp_precise', 'timestamp', 'sentAt', 'createdAt']) {
          const value = Number(message && message[key]);
          if (Number.isFinite(value) && value > 0) return value < 1_000_000_000_000 ? value * 1000 : value;
        }
        return 0;
      };
      const messageKey = (message) => {
        const id = String(message && (
          message.messageID || message.messageId || message.mid || message.id
        ) || '').trim();
        if (id) return 'id:' + id;
        const sender = String(message && (message.senderID || message.senderId) || '');
        const body = String(message && (message.body || message.text || message.snippet) || '');
        const attachments = JSON.stringify(message && message.attachments || []);
        return 'fallback:' + sender + ':' + timestampOf(message) + ':' + body + ':' + attachments;
      };

      // Messenger/FCA can cap a history response at 15–20 rows even when a
      // larger count is requested. Walk older cursors until limit+1 unique
      // messages are collected or the source returns no advancing page.
      const rowsById = new Map();
      let cursor = timestamp;
      let pages = 0;
      while (rowsById.size < limit + 1 && pages < 10) {
        const remaining = limit + 1 - rowsById.size;
        const page = await api.getThreadHistory(threadId, Math.min(101, remaining), cursor);
        pages += 1;
        const pageRows = Array.isArray(page) ? page : [];
        if (!pageRows.length) break;
        const previousSize = rowsById.size;
        for (const message of pageRows) {
          if (!message || typeof message !== 'object') continue;
          const key = messageKey(message);
          if (!rowsById.has(key)) rowsById.set(key, message);
        }
        if (rowsById.size === previousSize) break;
        const ordered = [...rowsById.values()].sort((left, right) => {
          const a = timestampOf(left), b = timestampOf(right);
          return a && b ? a - b : 0;
        });
        const oldestTimestamp = ordered.length ? timestampOf(ordered[0]) : 0;
        if (!oldestTimestamp || (cursor != null && oldestTimestamp >= cursor)) break;
        cursor = oldestTimestamp;
      }
      const rows = [...rowsById.values()];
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
      const orderedRows = rows.slice().sort((left, right) => {
        const a = timestampOf(left), b = timestampOf(right);
        return a && b ? a - b : 0;
      });
      const hasMore = orderedRows.length > limit;
      const pageRows = hasMore ? orderedRows.slice(-limit) : orderedRows;
      return { messages: safeValue(pageRows), hasMore, pages };
    }

    case 'send': {
      if (payload.userInitiated !== true) {
        throw new Error('Message sending requires an explicit user action');
      }
      const api = requireContext().api;
      const threadId = String(payload.threadId || '').trim();
      if (!threadId) throw new Error('threadId is required');
      const message = { body: String(payload.body || '') };
      if (payload.replyToMessage) message.replyToMessage = String(payload.replyToMessage);
      if (Array.isArray(payload.mentions)) {
        const mentions = payload.mentions.slice(0, 500).map((mention) => ({
          id: String(mention && mention.id || ''),
          tag: String(mention && mention.tag || ''),
          fromIndex: Number(mention && mention.fromIndex),
          type: mention && mention.type === 't' ? 't' : 'p'
        })).filter((mention) =>
          /^\d+$/.test(mention.id) &&
          /^@[^\s@][^\r\n]{0,99}$/.test(mention.tag) &&
          Number.isSafeInteger(mention.fromIndex) &&
          mention.fromIndex >= 0 &&
          mention.fromIndex < message.body.length &&
          message.body.startsWith(mention.tag, mention.fromIndex)
        );
        if (mentions.length) message.mentions = mentions;
      }
      try {
        if (payload.attachmentBase64) {
          const bytes = Buffer.from(String(payload.attachmentBase64), 'base64');
          if (!bytes.length || bytes.length > 20 * 1024 * 1024) throw new Error('Attachment must be between 1 byte and 20 MB');
          const filename = String(payload.attachmentName || 'attachment.bin').replace(/[\\/\\r\\n]/g, '_').slice(0, 180);
          const contentType = /\.wav$/i.test(filename) ? 'audio/wav' : String(payload.attachmentType || 'application/octet-stream').slice(0, 120);
          uploadProgress = { active: true, loaded: 0, total: bytes.length, cancelable: true };
          const controller = new AbortController();
          uploadAbortController = controller;
          try {
            const uploaded = await api.uploadAttachment(
              { buffer: bytes, filename, contentType },
              undefined,
              {
                signal: controller.signal,
                onProgress: (loaded, total) => {
                  const fraction = total > 0 ? Math.max(0, Math.min(1, loaded / total)) : 0;
                  uploadProgress = { active: true, loaded: Math.min(bytes.length, Math.floor(bytes.length * fraction)), total: bytes.length, cancelable: true };
                }
              }
            );
            if (controller.signal.aborted) throw new Error('Attachment upload canceled');
            if (!Array.isArray(uploaded) || uploaded.length === 0) throw new Error('FCA attachment upload returned no media IDs');
            const attachment = uploaded.map((item) => {
              const key = item && Object.keys(item).find((name) => /^(?:image_id|video_id|audio_id|file_id|gif_id|fbid|id)$/.test(name));
              if (!key) throw new Error('FCA returned an unsupported attachment reference');
              return [key, item[key]];
            });
            message.attachment = attachment.length === 1 ? attachment[0] : attachment;
          } finally {
            bytes.fill(0);
            if (uploadAbortController === controller) uploadAbortController = null;
          }
        }
        if (uploadAbortController?.signal.aborted) throw new Error('Attachment upload canceled');
        const result = await api.sendMessage(
          message,
          threadId,
          undefined,
          undefined,
          payload.newConversation === true
        );
        return { sent: true, result: safeValue(result || {}) };
      } finally {
        uploadProgress = null;
      }
    }

    case 'uploadProgress': {
      requireContext();
      return uploadProgress ? { ...uploadProgress } : { active: false, loaded: 0, total: 0 };
    }

    case 'cancelUpload': {
      requireContext();
      if (uploadAbortController && !uploadAbortController.signal.aborted) {
        uploadAbortController.abort();
        return { canceled: true };
      }
      return { canceled: false };
    }

    case 'messageAction': {
      const api = requireContext().api;
      const action = String(payload.action || '');
      const messageId = String(payload.messageId || '').trim();
      const messageIds = Array.isArray(payload.messageIds)
        ? [...new Set(payload.messageIds.map((id) => String(id).trim()).filter(Boolean))]
        : [];
      const threadId = String(payload.threadId || '').trim();
      const findMessageId = (value, depth = 0) => {
        if (!value || typeof value !== 'object' || depth > 7) return '';
        if (Array.isArray(value)) {
          for (const item of value) {
            const found = findMessageId(item, depth + 1);
            if (found) return found;
          }
          return '';
        }
        for (const key of ['messageID', 'messageId', 'message_id', 'mid', 'message_id_to_unsend', 'targetMessageID', 'targetMessageId']) {
          const candidate = String(value[key] ?? '').trim();
          if (candidate && candidate !== '0' && candidate !== 'null') return candidate;
        }
        for (const item of Object.values(value)) {
          const found = findMessageId(item, depth + 1);
          if (found) return found;
        }
        return '';
      };
      if ((!messageId && !(action === 'delete' && messageIds.length)) || !threadId) {
        throw new Error('messageId and threadId are required');
      }
      if (action === 'delete') {
        if (typeof api.deleteMessage !== 'function') throw new Error('Delete message is not available');
        await api.deleteMessage(messageIds.length ? messageIds : messageId);
      } else if (action === 'unsend') {
        if (typeof api.unsendMessage === 'function') await api.unsendMessage(messageId, threadId);
        else if (typeof api.unsendMessageMqtt === 'function') await api.unsendMessageMqtt(messageId, threadId);
        else throw new Error('Unsend is not available');
      } else if (action === 'edit') {
        if (typeof api.editMessage !== 'function') throw new Error('Edit message is not available');
        await api.editMessage(String(payload.text || ''), messageId);
      } else if (action === 'react') {
        if (typeof api.setMessageReaction !== 'function') throw new Error('Message reactions are not available');
        await api.setMessageReaction(String(payload.reaction || '👍'), messageId, threadId);
      } else if (action === 'forward') {
        const targetThreadId = String(payload.targetThreadId || '').trim();
        if (!targetThreadId) throw new Error('Choose a destination conversation');
        if (typeof api.forwardAttachment !== 'function') throw new Error('Message forwarding is not available');
        await api.forwardAttachment(targetThreadId, messageId);
      } else if (action === 'pin' || action === 'unpin') {
        if (typeof api.pinMessage !== 'function') throw new Error('Message pinning is not available');
        await api.pinMessage(action === 'pin', messageId, threadId);
      } else if (action === 'get') {
        const hasMediaUrl = (value) => {
          if (!value || typeof value !== 'object') return false;
          if (Array.isArray(value)) return value.some(hasMediaUrl);
          const mediaKeys = new Set([
            'url', 'playableUrl', 'downloadUrl', 'sourceUrl', 'previewUrl',
            'largePreviewUrl', 'thumbnailUrl', 'animatedGifUrl', 'rawGifImage',
            'animatedWebpUrl'
          ]);
          return Object.entries(value).some(([key, item]) =>
            (mediaKeys.has(key) && typeof item === 'string' && /^https:\/\//i.test(item)) ||
            (item && typeof item === 'object' && hasMediaUrl(item))
          );
        };
        let message = null;
        let getError = null;
        if (typeof api.getMessage === 'function') {
          try { message = await api.getMessage(threadId, messageId); }
          catch (error) { getError = error; }
        }
        // The direct message query can omit ephemeral attachment metadata. Reconcile
        // against canonical thread history on this explicit user-open request only.
        if (!message || !hasMediaUrl(message)) {
          try {
            if (typeof api.getThreadHistory === 'function') {
              const history = await api.getThreadHistory(threadId, 100, null);
              const rows = Array.isArray(history) ? history : [];
              const match = rows.find((item) => findMessageId(item) === messageId);
              if (match && (!message || hasMediaUrl(match))) message = match;
            }
          } catch (historyError) {
            if (!message) throw historyError;
          }
        }
        if (!message && getError) throw getError;
        if (!message) throw new Error('Message details are no longer available');
        return { message: safeValue(message) };
      } else {
        throw new Error('Unsupported message action');
      }
      return { success: true };
    }

    case 'threadAction': {
      const api = requireContext().api;
      const action = String(payload.action || '');
      const threadId = String(payload.threadId || '').trim();
      if (action !== 'createGroup' && !threadId) throw new Error('threadId is required');
      if (action === 'createGroup') {
        if (typeof api.createNewGroup !== 'function') throw new Error('Group creation is not available');
        const userIds = Array.isArray(payload.userIds)
          ? [...new Set(payload.userIds.map((id) => String(id).trim()).filter(Boolean))]
          : [];
        if (userIds.length < 2) throw new Error('At least two member IDs are required');
        const title = String(payload.title || '').trim();
        const created = await api.createNewGroup(userIds, title);
        const threadId = String(
          (created && (created.threadID || created.threadId || created.thread_id)) ||
          (typeof created === 'string' ? created : '')
        );
        return { success: true, threadId, result: safeValue(created || {}) };
      }
      if (action === 'rename') await api.setTitle(String(payload.title || ''), threadId);
      else if (action === 'mute') {
        if (typeof api.muteThread !== 'function') throw new Error('Messenger mute control is unavailable');
        const muteSeconds = payload.seconds == null ? 3600 : Number(payload.seconds);
        if (!Number.isFinite(muteSeconds) || muteSeconds < -1) throw new Error('Invalid mute duration');
        await api.muteThread(threadId, muteSeconds);
      }
      else if (action === 'archive') await api.changeArchivedStatus(threadId, Boolean(payload.enabled));
      else if (action === 'delete') await api.deleteThread(threadId);
      else if (action === 'color') await api.changeThreadColor(String(payload.color || ''), threadId);
      else if (action === 'emoji') await api.changeThreadEmoji(String(payload.emoji || ''), threadId);
      else if (action === 'addMembers') {
        const ids = Array.isArray(payload.userIds) ? payload.userIds.map(String) : [];
        if (!ids.length) throw new Error('At least one member ID is required');
        await api.addUserToGroup(ids, threadId);
      } else if (action === 'removeMember') await api.removeUserFromGroup(String(payload.userId || ''), threadId);
      else if (action === 'nickname') await api.changeNickname(String(payload.nickname || ''), threadId, String(payload.userId || ''));
      else if (action === 'admin') await api.changeAdminStatus(threadId, String(payload.userId || ''), Boolean(payload.enabled));
      else if (action === 'poll') {
        const options = Array.isArray(payload.options) ? payload.options.map((text) => ({ text: String(text) })) : [];
        if (options.length < 2) throw new Error('A poll needs at least two options');
        await api.createPoll(threadId, String(payload.question || ''), options);
      } else throw new Error('Unsupported conversation action');
      return { success: true };
    }

    case 'markRead': {
      const api = requireContext().api;
      const threadId = String(payload.threadId || '').trim();
      if (!threadId) throw new Error('threadId is required');
      await api.markAsRead(threadId, true);
      return { marked: true };
    }

    case 'messageRequest': {
      const api = requireContext().api;
      const threadId = String(payload.threadId || '').trim();
      if (!threadId) throw new Error('threadId is required');
      if (typeof api.handleMessageRequest !== 'function') throw new Error('Message requests are not available');
      await api.handleMessageRequest(threadId, Boolean(payload.accept));
      return { handled: true, accepted: Boolean(payload.accept) };
    }

    case 'friends': {
      const api = requireContext().api;
      if (typeof api.getFriendsList !== 'function') throw new Error('Friends list is not available');
      const friends = await api.getFriendsList();
      return { friends: safeValue(friends || []) };
    }

    case 'resolveUser': {
      const api = requireContext().api;
      const query = String(payload.query || '').trim();
      if (!query) throw new Error('Enter a Facebook name or user ID');
      if (/^\d+$/.test(query)) return { users: [{ userID: query, name: query }] };
      if (typeof api.getUserID !== 'function') throw new Error('User search is not available');
      const users = await api.getUserID(query);
      return { users: safeValue(users || []) };
    }

    case 'markReadAll': {
      const api = requireContext().api;
      if (typeof api.markAsReadAll !== 'function') throw new Error('Mark all as read is not available');
      await api.markAsReadAll();
      return { marked: true };
    }

    case 'events': {
      requireContext();
      const after = Math.max(0, Number(payload.after) || 0);
      const collect = () => ({
        latestId: eventSequence,
        events: events.filter((item) => item.id > after)
      });
      const available = collect();
      if (available.events.length) return available;
      // Hold one authenticated bridge request open. MQTT wakes it immediately,
      // so Android does not have to poll history or wait for a fixed interval.
      return await new Promise((resolve) => {
        let settled = false;
        const finish = () => {
          if (settled) return;
          settled = true;
          clearTimeout(timer);
          eventWaiters.delete(finish);
          resolve(collect());
        };
        const timer = setTimeout(finish, 20_000);
        eventWaiters.add(finish);
      });
    }

    case 'logout':
      await closeCurrentSession();
      resetEventStream();
      return { loggedOut: true };

    default:
      throw new Error('Unknown FCA bridge method');
  }
}

// Use an authenticated loopback TCP bridge. Android LocalSocket filesystem
// namespace is inconsistent across Android builds; loopback TCP is supported
// by both Node and Android and remains private to this device.
const server = net.createServer((socket) => {
  socket.setEncoding('utf8');
  let buffer = '';
  socket.on('data', (chunk) => {
    buffer += chunk;
    if (buffer.length > 28 * 1024 * 1024) {
      socket.end(JSON.stringify({ ok: false, error: 'Request is too large' }) + '\n');
      return;
    }
    const newline = buffer.indexOf('\n');
    if (newline < 0) return;
    const line = buffer.slice(0, newline);
    buffer = '';
    let request;
    try {
      request = JSON.parse(line);
    } catch {
      socket.end(JSON.stringify({ ok: false, error: 'Invalid JSON request' }) + '\n');
      return;
    }
    if (request.token !== bridgeToken) {
      socket.end(JSON.stringify({ id: request.id, ok: false, error: 'Bridge authentication failed' }) + '\n');
      return;
    }
    Promise.resolve()
      .then(() => handle(String(request.method || ''), request.payload || {}))
      .then((result) => socket.end(JSON.stringify({ id: request.id, ok: true, result }) + '\n'))
      .catch((error) => socket.end(JSON.stringify({ id: request.id, ok: false, error: safeError(error) }) + '\n'));
  });
});

function publishRuntimeStatus(state, extra = {}) {
  const runtimeStatus = {
    state,
    node: process.version,
    mobile: process.versions.mobile || null,
    napi: process.versions.napi || null,
    platform: process.platform,
    arch: process.arch,
    sqlite: (() => {
      try { return typeof require('node:sqlite').DatabaseSync === 'function'; }
      catch { return false; }
    })(),
    bridgePort: server.address() && server.address().port,
    bridgeToken,
    ...extra
  };
  fs.writeFileSync(statusPath, JSON.stringify(runtimeStatus), { mode: 0o600 });
}

Promise.resolve()
  .then(() => ensureDatabaseReady())
  .then(() => {
    server.listen(0, '127.0.0.1', () => {
      publishRuntimeStatus('ready');
    });
  })
  .catch((error) => {
    publishRuntimeStatus('error', { message: safeError(error) });
  });

process.on('exit', () => {
  try { server.close(); } catch { }
});
