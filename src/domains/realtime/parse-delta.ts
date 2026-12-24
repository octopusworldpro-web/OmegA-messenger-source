/**
 * Parses MQTT delta payloads into normalized events: NewMessage, ClientPayload (reactions, unsend, reply), read receipts, etc.
 */
import logger from "../../func/logger";
import formatMod from "../../utils/format";
import { dispatchAutomaticReceipts } from "./auto-receipts";

const {
  formatDeltaEvent,
  formatDeltaMessage,
  formatDeltaQuotedMessage,
  formatIncomingAttachment,
  formatDeltaReadReceipt,
  formatID,
  getType,
  decodeClientPayload,
} = formatMod;

function emitThreadInfoEvent(ctx: Loose, globalCallback: Loose, payload: Loose) {
  globalCallback(null, payload);
  if (
    payload &&
    payload.type === "event" &&
    payload.threadID != null &&
    typeof ctx._syncThreadInfoFromEvent === "function"
  ) {
    try {
      ctx._syncThreadInfoFromEvent(payload);
    } catch {
      /* ignore */
    }
  }
}

function createParseDelta(deps: Loose) {
  const { parseAndCheckLogin } = deps;
  return function parseDelta(defaultFuncs: Loose, api: Loose, ctx: Loose, globalCallback: Loose, { delta }: { delta: Loose }) {
    if (delta.class === "NewMessage") {
      const resolveAttachmentUrl = (i: number) => {
        if (!delta.attachments || i === delta.attachments.length || getType(delta.attachments) !== "Array") {
          let fmtMsg;
          try {
            fmtMsg = formatDeltaMessage(delta);
          } catch (err) {
            return;
          }
          if (fmtMsg) {
            if (!ctx.globalOptions.selfListen && fmtMsg.senderID === ctx.userID) return;
            if (typeof ctx._updateThreadFromMessage === "function") {
              try {
                ctx._updateThreadFromMessage(fmtMsg);
              } catch { }
            }
            dispatchAutomaticReceipts(api, ctx.globalOptions || {}, fmtMsg, logger);
            globalCallback(null, fmtMsg);
          }
        } else {
          const attachment = delta.attachments[i];
          if (attachment && attachment.mercury && attachment.mercury.attach_type === "photo") {
            api.resolvePhotoUrl(attachment.fbid, (err: Loose, url: string) => {
              if (!err && attachment.mercury && attachment.mercury.metadata) {
                attachment.mercury.metadata.url = url;
              }
              resolveAttachmentUrl(i + 1);
            });
          } else {
            resolveAttachmentUrl(i + 1);
          }
        }
      };
      resolveAttachmentUrl(0);
    } else if (delta.class === "ClientPayload") {
      const clientPayload = decodeClientPayload(delta.payload);
      if (clientPayload && clientPayload.deltas) {
        for (const d of clientPayload.deltas) {
          if (d.deltaReadReceipt && !!ctx.globalOptions.listenEvents) {
            const readReceipt = formatDeltaReadReceipt(d.deltaReadReceipt);
            if (readReceipt.threadID && readReceipt.reader) globalCallback(null, readReceipt);
          } else if (d.deltaMessageReaction && !!ctx.globalOptions.listenEvents) {
            const messageReactionThreadID = (
              d.deltaMessageReaction.threadKey.threadFbId
                ? d.deltaMessageReaction.threadKey.threadFbId
                : d.deltaMessageReaction.threadKey.otherUserFbId
            ).toString();
            const messageReactionID = String(d.deltaMessageReaction.messageId);
            if (!(ctx._messageThreadById instanceof Map)) {
              ctx._messageThreadById = new Map<string, string>();
            }
            ctx._messageThreadById.set(messageReactionID, messageReactionThreadID);
            while (ctx._messageThreadById.size > 5000) {
              const oldestMessageID = ctx._messageThreadById.keys().next().value;
              if (oldestMessageID === undefined) break;
              ctx._messageThreadById.delete(oldestMessageID);
            }
            const messageReaction = {
              type: "message_reaction",
              threadID: messageReactionThreadID,
              messageID: messageReactionID,
              reaction: d.deltaMessageReaction.reaction,
              senderID: d.deltaMessageReaction.senderId.toString(),
              userID: d.deltaMessageReaction.userId.toString()
            };
            globalCallback(null, messageReaction);
          } else if (d.deltaRecallMessageData && !!ctx.globalOptions.listenEvents) {
            const messageUnsend = {
              type: "message_unsend",
              threadID: (d.deltaRecallMessageData.threadKey.threadFbId ? d.deltaRecallMessageData.threadKey.threadFbId : d.deltaRecallMessageData.threadKey.otherUserFbId).toString(),
              messageID: d.deltaRecallMessageData.messageID,
              senderID: d.deltaRecallMessageData.senderID.toString(),
              deletionTimestamp: d.deltaRecallMessageData.deletionTimestamp,
              timestamp: d.deltaRecallMessageData.timestamp
            };
            globalCallback(null, messageUnsend);
          } else if (d.deltaMessageReply) {
            let callbackToReturn: Loose;
            try {
              const replyData = d.deltaMessageReply;
              const rawMessage = replyData.message || replyData.messageData || replyData;
              const nestedMessage = rawMessage?.message && typeof rawMessage.message === "object"
                ? rawMessage.message : null;
              const msg = nestedMessage ? { ...rawMessage, ...nestedMessage } : rawMessage;
              const messageMetadata = msg?.messageMetadata || msg?.message_metadata ||
                rawMessage?.messageMetadata || rawMessage?.message_metadata ||
                replyData.messageMetadata || replyData.message_metadata || {};
              const threadKey = messageMetadata.threadKey || messageMetadata.thread_key ||
                msg?.threadKey || msg?.thread_key || rawMessage?.threadKey || rawMessage?.thread_key ||
                replyData.threadKey || replyData.thread_key || {};
              if (!msg || !threadKey || Object.keys(threadKey).length === 0) {
                logger("parseDelta: group/direct reply is missing its thread key", "warn");
                return;
              }
              const normalizedMessage = { ...msg, messageMetadata: { ...messageMetadata, threadKey } };
              callbackToReturn = { ...formatDeltaQuotedMessage(normalizedMessage), type: "message_reply" };
            const repliedToMessage = replyData.repliedToMessage || replyData.replied_to_message?.message ||
              replyData.replied_to_message || replyData.replyToMessage || replyData.reply_to_message;
            if (repliedToMessage) {
              callbackToReturn.messageReply = formatDeltaQuotedMessage(repliedToMessage, callbackToReturn.threadID);
            } else if (replyData.replyToMessageId || replyData.reply_to_message_id) {
              const replyTarget = replyData.replyToMessageId || replyData.reply_to_message_id;
              const replyTargetId = typeof replyTarget === "object"
                ? replyTarget.id || replyTarget.messageId || replyTarget.message_id : replyTarget;
              if (!replyTargetId) throw new Error("Reply delta is missing its quoted message ID");
              return defaultFuncs.post("https://www.facebook.com/api/graphqlbatch/", ctx.jar, {
                av: ctx.globalOptions.pageID,
                queries: JSON.stringify({
                  o0: {
                    doc_id: "2848441488556444",
                    query_params: {
                      thread_and_message_id: {
                        thread_id: callbackToReturn.threadID,
                        message_id: replyTargetId
                      }
                    }
                  }
                })
              }).then(parseAndCheckLogin(ctx, defaultFuncs)).then((resData: Loose) => {
                if (resData[resData.length - 1].error_results > 0) throw resData[0].o0.errors;
                if (resData[resData.length - 1].successful_results === 0) throw { error: "forcedFetch: there was no successful_results", res: resData };
                const fetchData = resData?.[0]?.o0?.data?.message;
                if (!fetchData?.message || !fetchData?.message_sender) {
                  throw new Error("Quoted message response is missing message or sender data");
                }
                const fetchedMessage = fetchData.message;
                const fetchedBody = String(fetchedMessage.text || "");
                const mobj: Record<string, Loose> = {};
                const ranges = Array.isArray(fetchedMessage.ranges) ? fetchedMessage.ranges : [];
                for (const range of ranges) {
                  const entityID = range?.entity?.id;
                  if (entityID == null) continue;
                  const offset = Number(range.offset) || 0;
                  const length = Number(range.length) || 0;
                  mobj[String(entityID)] = fetchedBody.substring(offset, offset + length);
                }
                callbackToReturn.messageReply = {
                  type: "Message",
                  threadID: callbackToReturn.threadID,
                  messageID: String(fetchData.message_id || ""),
                  senderID: String(fetchData.message_sender.id || ""),
                  attachments: (Array.isArray(fetchedMessage.blob_attachment) ? fetchedMessage.blob_attachment : [])
                    .map((att: Loose) => formatIncomingAttachment({ blob_attachment: att })),
                  args: fetchedBody.trim() ? fetchedBody.trim().split(/\s+/) : [],
                  body: fetchedBody,
                  isGroup: callbackToReturn.isGroup,
                  mentions: mobj,
                  timestamp: Number.parseInt(String(fetchData.timestamp_precise || 0), 10) || 0
                };
              }).catch((err: Loose) => {
                const errMsg = err && err.message ? err.message : String(err || "Unknown error");
                logger(`parseDelta message_reply fetch error: ${errMsg}`, "warn");
              }).finally(() => {
                if (callbackToReturn) {
                  if (!ctx.globalOptions.selfListen && callbackToReturn.senderID === ctx.userID) return;
                  globalCallback(null, callbackToReturn);
                }
              });
            } else {
              if (callbackToReturn) callbackToReturn.delta = d;
            }
            } catch (err: Loose) {
              const errMsg = err && err.message ? err.message : String(err || "Unknown error");
              logger(`parseDelta message_reply error: ${errMsg}`, "warn");
              return;
            }
            if (callbackToReturn) {
              if (!ctx.globalOptions.selfListen && callbackToReturn.senderID === ctx.userID) return;
              globalCallback(null, callbackToReturn);
            }
          }
        }
        return;
      }
    }
    switch (delta.class) {
      case "ReadReceipt": {
        let fmtMsg;
        try {
          fmtMsg = formatDeltaReadReceipt(delta);
        } catch (err) {
          return;
        }
        globalCallback(null, fmtMsg);
        break;
      }
      case "AdminTextMessage": {
        switch (delta.type) {
          case "instant_game_dynamic_custom_update":
          case "accept_pending_thread":
          case "confirm_friend_request":
          case "shared_album_delete":
          case "shared_album_addition":
          case "pin_messages_v2":
          case "unpin_messages_v2":
          case "change_thread_theme":
          case "change_thread_nickname":
          case "change_thread_icon":
          case "change_thread_quick_reaction":
          case "change_thread_admins":
          case "group_poll":
          case "joinable_group_link_mode_change":
          case "magic_words":
          case "change_thread_approval_mode":
          case "messenger_call_log":
          case "participant_joined_group_call":
          case "rtc_call_log":
          case "update_vote": {
            let fmtMsg;
            try {
              fmtMsg = formatDeltaEvent(delta);
            } catch (err) {
              return;
            }
            emitThreadInfoEvent(ctx, globalCallback, fmtMsg);
            break;
          }
        }
        break;
      }
      case "ForcedFetch": {
        if (!delta.threadKey) return;
        const mid = delta.messageId;
        const tid = delta.threadKey.threadFbId;
        if (mid && tid) {
          const form = {
            av: ctx.globalOptions.pageID,
            queries: JSON.stringify({
              o0: {
                doc_id: "2848441488556444",
                query_params: {
                  thread_and_message_id: {
                    thread_id: tid.toString(),
                    message_id: mid
                  }
                }
              }
            })
          };
          defaultFuncs.post("https://www.facebook.com/api/graphqlbatch/", ctx.jar, form).then(parseAndCheckLogin(ctx, defaultFuncs)).then((resData: Loose) => {
            if (resData[resData.length - 1].error_results > 0) throw resData[0].o0.errors;
            if (resData[resData.length - 1].successful_results === 0) throw { error: "forcedFetch: there was no successful_results", res: resData };
            const fetchData = resData[0].o0.data.message;
            if (getType(fetchData) === "Object") {
              switch (fetchData.__typename) {
                case "ThreadImageMessage":
                  if ((!ctx.globalOptions.selfListen && fetchData.message_sender.id.toString() === ctx.userID) || !ctx.loggedIn) {} else {
                    emitThreadInfoEvent(ctx, globalCallback, {
                      type: "event",
                      threadID: formatID(tid.toString()),
                      logMessageType: "log:thread-image",
                      logMessageData: {
                        image: {
                          attachmentID: fetchData.image_with_metadata && fetchData.image_with_metadata.legacy_attachment_id,
                          width: fetchData.image_with_metadata && fetchData.image_with_metadata.original_dimensions.x,
                          height: fetchData.image_with_metadata && fetchData.image_with_metadata.original_dimensions.y,
                          url: fetchData.image_with_metadata && fetchData.image_with_metadata.preview.uri
                        }
                      },
                      logMessageBody: fetchData.snippet,
                      timestamp: fetchData.timestamp_precise,
                      author: fetchData.message_sender.id
                    });
                  }
                  break;
                case "UserMessage": {
                  const event = {
                    type: "message",
                    senderID: formatID(fetchData.message_sender.id),
                    body: fetchData.message.text || "",
                    threadID: formatID(tid.toString()),
                    messageID: fetchData.message_id,
                    attachments: [
                      {
                        type: "share",
                        ID: fetchData.extensible_attachment.legacy_attachment_id,
                        url: fetchData.extensible_attachment.story_attachment.url,
                        title: fetchData.extensible_attachment.story_attachment.title_with_entities.text,
                        description: fetchData.extensible_attachment.story_attachment.description.text,
                        source: fetchData.extensible_attachment.story_attachment.source,
                        image: ((fetchData.extensible_attachment.story_attachment.media || {}).image || {}).uri,
                        width: ((fetchData.extensible_attachment.story_attachment.media || {}).image || {}).width,
                        height: ((fetchData.extensible_attachment.story_attachment.media || {}).image || {}).height,
                        playable: ((fetchData.extensible_attachment.story_attachment.media || {}).is_playable || false),
                        duration: ((fetchData.extensible_attachment.story_attachment.media || {}).playable_duration_in_ms || 0),
                        subattachments: fetchData.extensible_attachment.subattachments,
                        properties: fetchData.extensible_attachment.story_attachment.properties
                      }
                    ],
                    mentions: {},
                    timestamp: parseInt(fetchData.timestamp_precise),
                    isGroup: fetchData.message_sender.id !== tid.toString()
                  };
                  globalCallback(null, event);
                  break;
                }
                default:
                  break;
              }
            } else {
              return;
            }
          }).catch((err: Loose) => {
            const errMsg = err && err.message ? err.message : String(err || "Unknown error");
            logger(`parseDelta ForcedFetch error: ${errMsg}`, "warn");
          });
        }
        break;
      }
      case "ThreadName":
      case "ParticipantsAddedToGroupThread":
      case "ParticipantLeftGroupThread": {
        let formattedEvent;
        try {
          formattedEvent = formatDeltaEvent(delta);
        } catch (err) {
          return;
        }
        if (!ctx.globalOptions.selfListen && formattedEvent.author.toString() === ctx.userID) return;
        if (!ctx.loggedIn) return;
        emitThreadInfoEvent(ctx, globalCallback, formattedEvent);
        break;
      }
      case "NewMessage": {
          const hasLiveLocation = (d: Loose) => {
            const attachment = d.attachments && d.attachments[0] && d.attachments[0].mercury && d.attachments[0].mercury.extensible_attachment;
            const storyAttachment = attachment && attachment.story_attachment;
            return storyAttachment && storyAttachment.style_list && storyAttachment.style_list.includes("message_live_location");
        };
        if (delta.attachments && delta.attachments.length === 1 && hasLiveLocation(delta)) {
          delta.class = "UserLocation";
          try {
            const fmtMsg = formatDeltaEvent(delta);
            emitThreadInfoEvent(ctx, globalCallback, fmtMsg);
          } catch (err) {}
        }
        break;
      }
    }
  };
}

export = createParseDelta;



