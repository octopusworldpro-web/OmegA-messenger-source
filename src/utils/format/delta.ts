"use strict";

import attachment from "./attachment";
import { formatID } from "./utils";

const { formatIncomingAttachment } = attachment;

function getAdminTextMessageType(m: Loose) {
  const type = m && (m.type || m);
  switch (type) {
    case "joinable_group_link_mode_change":
      return "log:link-status";
    case "magic_words":
      return "log:magic-words";
    case "change_thread_theme":
      return "log:thread-color";
    case "change_thread_icon":
    case "change_thread_quick_reaction":
      return "log:thread-icon";
    case "change_thread_nickname":
      return "log:user-nickname";
    case "change_thread_admins":
      return "log:thread-admins";
    case "group_poll":
      return "log:thread-poll";
    case "change_thread_approval_mode":
      return "log:thread-approval-mode";
    case "messenger_call_log":
    case "participant_joined_group_call":
      return "log:thread-call";
    case "pin_messages_v2":
      return "log:thread-pinned";
    case "unpin_messages_v2":
      return "log:unpin-message";
    default:
      return m && m.type != null ? m.type : type;
  }
}

function formatDeltaEvent(m: Loose) {
  var logMessageType;
  var logMessageData;
  switch (m.class) {
    case "AdminTextMessage":
      logMessageType = getAdminTextMessageType(m);
      logMessageData = m.untypedData;
      break;
    case "ThreadName":
      logMessageType = "log:thread-name";
      logMessageData = { name: m.name };
      break;
    case "ParticipantsAddedToGroupThread":
      logMessageType = "log:subscribe";
      logMessageData = { addedParticipants: m.addedParticipants };
      break;
    case "ParticipantLeftGroupThread":
      logMessageType = "log:unsubscribe";
      logMessageData = { leftParticipantFbId: m.leftParticipantFbId };
      break;
    case "UserLocation": {
      logMessageType = "log:user-location";
      logMessageData = {
        Image:
          m.attachments[0].mercury.extensible_attachment.story_attachment.media
            .image,
        Location:
          m.attachments[0].mercury.extensible_attachment.story_attachment.target
            .location_title,
        coordinates:
          m.attachments[0].mercury.extensible_attachment.story_attachment.target
            .coordinate,
        url: m.attachments[0].mercury.extensible_attachment.story_attachment
          .url,
      };
    }
    case "ApprovalQueue":
      logMessageType = "log:approval-queue";
      logMessageData = {
        approvalQueue: {
          action: m.action,
          recipientFbId: m.recipientFbId,
          requestSource: m.requestSource,
          ...m.messageMetadata,
        },
      };
  }
  return {
    type: "event",
    threadID: formatID(
      (
        m.messageMetadata.threadKey.threadFbId ||
        m.messageMetadata.threadKey.otherUserFbId
      ).toString(),
    ),
    logMessageType: logMessageType,
    logMessageData: logMessageData,
    logMessageBody: m.messageMetadata.adminText,
    author: m.messageMetadata.actorFbId,
    participantIDs: (m?.participants || []).map((e: Loose) => String(e)),
  };
}

function getMentionsFromDeltaMessage(m: Loose) {
  var body = m.body || "";
  var mentions: Record<string, string> = {};
  var mdata: Loose[] = [];
  if (m.data && m.data.prng) {
    try {
      mdata = JSON.parse(m.data.prng);
    } catch (e) {
      mdata = [];
    }
  }
  if (mdata.length > 0) {
    for (var i = 0; i < mdata.length; i++) {
      const row = mdata[i] as { i?: Loose; o?: Loose; l?: Loose };
      var mentionId = row.i;
      var o = parseInt(String(row.o ?? ""), 10) || 0;
      var l = parseInt(String(row.l ?? ""), 10) || 0;
      mentions[String(mentionId)] = body.substring(o, o + l);
    }
    return mentions;
  }
  var md = m.messageMetadata;
  if (
    md &&
    md.data &&
    md.data.data &&
    md.data.data.Gb &&
    md.data.data.Gb.asMap &&
    md.data.data.Gb.asMap.data
  ) {
    var gbData = md.data.data.Gb.asMap.data;
    for (var key in gbData) {
      if (!Object.prototype.hasOwnProperty.call(gbData, key)) continue;
      var entry = gbData[key];
      if (entry && entry.asMap && entry.asMap.data) {
        var d = entry.asMap.data;
        var midId = d.id && d.id.asLong ? String(d.id.asLong) : null;
        var offset = parseInt(
          String(d.offset && d.offset.asLong ? d.offset.asLong : 0),
          10,
        );
        var len = parseInt(
          String(d.length && d.length.asLong ? d.length.asLong : 0),
          10,
        );
        if (midId != null) {
          mentions[midId] = body.substring(offset, offset + len);
        }
      }
    }
  }
  return mentions;
}

export function formatDeltaQuotedMessage(m: Loose, fallbackThreadID?: string): Loose {
  // Reply deltas can be flat or wrapped around the actual message object.
  const nested = m?.message && typeof m.message === "object" ? m.message : null;
  const source = nested ? { ...m, ...nested } : (m || {});
  const metadata = source?.messageMetadata || source?.message_metadata ||
    m?.messageMetadata || m?.message_metadata || {};
  const threadKey = metadata.threadKey || metadata.thread_key ||
    source?.threadKey || source?.thread_key || m?.threadKey || m?.thread_key || {};
  const threadFbId = threadKey.threadFbId || threadKey.thread_fbid;
  const otherUserFbId = threadKey.otherUserFbId || threadKey.other_user_id || threadKey.otherUserId;
  const threadID = String(threadFbId || otherUserFbId || source?.threadID || source?.threadId ||
    m?.threadID || m?.threadId || fallbackThreadID || "");
  const body = String(source?.body || source?.text || source?.message_text || "");
  const mentions = getMentionsFromDeltaMessage(source);
  const sender = source?.message_sender || source?.sender || {};
  return {
    type: "Message",
    threadID: threadID ? formatID(threadID) : "",
    messageID: String(metadata.messageId || metadata.message_id || source?.messageId || source?.message_id || source?.mid || ""),
    senderID: String(metadata.actorFbId || metadata.actor_fbid || source?.senderID || source?.senderId || sender?.id || ""),
    attachments: (Array.isArray(source?.attachments) ? source.attachments : []).map(formatIncomingAttachment),
    args: body.trim() ? body.trim().split(/\s+/) : [],
    body,
    isGroup: !!threadFbId,
    mentions,
    timestamp: Number.parseInt(String(metadata.timestamp || metadata.timestamp_ms || source?.timestamp || source?.timestamp_ms || 0), 10) || 0,
    participantIDs: (Array.isArray(source?.participants) ? source.participants : []).map((id: Loose) => formatID(String(id)))
  };
}

export function formatDeltaMessage(m: Loose) {
  const md = m?.messageMetadata || m?.message_metadata || {};
  const threadKey = md.threadKey || md.thread_key || m?.threadKey || m?.thread_key || {};
  const threadFbId = threadKey.threadFbId || threadKey.thread_fbid;
  const otherUserFbId = threadKey.otherUserFbId || threadKey.other_user_id || threadKey.otherUserId;
  const body = String(m?.body || "");
  const event: Loose = {
    type: "message",
    senderID: formatID(String(md.actorFbId || md.actor_fbid || m?.senderID || m?.senderId || "")),
    threadID: formatID(String(threadFbId || otherUserFbId || m?.threadID || m?.threadId || "")),
    messageID: String(md.messageId || ""),
    args: body.trim() ? body.trim().split(/\s+/) : [],
    body,
    attachments: (Array.isArray(m?.attachments) ? m.attachments : []).map(formatIncomingAttachment),
    mentions: getMentionsFromDeltaMessage(m || {}),
    timestamp: md.timestamp,
    isGroup: !!threadFbId,
    participantIDs: (Array.isArray(m?.participants) ? m.participants : []).map((p: Loose) => formatID(String(p))),
    isUnread: md.isUnread !== undefined ? md.isUnread : false
  };
  const quoted = m?.repliedToMessage || m?.replied_to_message?.message;
  if (quoted) {
    event.type = "message_reply";
    event.messageReply = formatDeltaQuotedMessage(quoted, event.threadID);
  }
  return event;
}

function formatDeltaReadReceipt(delta: Loose) {
  const threadKey = delta?.threadKey || delta?.thread_key || {};
  const otherUserFbId = threadKey.otherUserFbId || threadKey.other_user_id;
  const threadFbId = threadKey.threadFbId || threadKey.thread_fbid;
  const threadID = threadFbId || otherUserFbId || "";
  return {
    reader: String(delta?.actorFbId || delta?.actor_fbid || otherUserFbId || ""),
    time: delta?.actionTimestampMs,
    threadID: formatID(String(threadID)),
    type: "read_receipt"
  };
}

export default {
  getAdminTextMessageType,
  formatDeltaEvent,
  formatDeltaMessage,
  formatDeltaQuotedMessage,
  getMentionsFromDeltaMessage,
  formatDeltaReadReceipt
};
