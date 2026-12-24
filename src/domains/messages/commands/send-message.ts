import { ensureNodeCallback, type NodeStyleCallback } from "../../../compat/callbackify";
import { publishLsRequestWithAck } from "../../../transport/realtime/ls-requests";
import { parseAndCheckLogin, saveCookies } from "../../../utils/client";
import type { MqttRequestClient } from "../../../transport/contracts/request";
import type {
  ReplyPayload,
  SendMessageAttachment,
  SendMessageEmojiSize,
  SendMessageObjectPayload,
  SendMessagePayload,
  SendMessageResult,
  StreamAttachment,
  UploadAttachmentResult
} from "../message.types";

export interface SendMessageContext {
  mqttClient?: MqttRequestClient | null;
  wsReqNumber?: number;
  wsTaskNumber?: number;
  userID?: string;
  i_userID?: string;
  clientID?: string;
  jar?: Loose;
  globalOptions?: { pageID?: string };
  _checkpointActive?: boolean;
}

export interface SendMessageCommandDeps {
  ctx: SendMessageContext;
  defaultFuncs?: Loose;
  uploadAttachment: (attachments: StreamAttachment[]) => Promise<UploadAttachmentResult>;
  generateOfflineThreadingID: () => string;
  generateThreadingID?: (clientID: string) => string;
  generateTimestampRelative?: () => string;
  getSignatureID?: () => string;
  isReadableStream: (value: Loose) => boolean;
  logError?: (scope: string, error: Loose) => void;
}

const inFlightSendActions = new Map<string, Promise<SendMessageResult>>();

const EMOJI_SIZES: Record<string, number> = {
  small: 1,
  medium: 2,
  large: 3
};

function toEmojiSize(size: SendMessageEmojiSize | undefined): number {
  if (typeof size === "number" && !Number.isNaN(size)) {
    return Math.min(3, Math.max(1, size));
  }

  if (typeof size === "string" && size in EMOJI_SIZES) {
    return EMOJI_SIZES[size];
  }

  return 1;
}

function hasLinks(text: string): boolean {
  return /(https?:\/\/|www\.|t\.me\/|fb\.me\/|youtu\.be\/|facebook\.com\/|youtube\.com\/)/i.test(text);
}

function extractIdsFromPayload(payload: Loose): { threadID: string | null; messageID: string | null } {
  let messageID: string | null = null;
  let threadID: string | null = null;

  function walk(node: Loose) {
    if (!Array.isArray(node)) {
      return;
    }

    if (node[0] === 5 && (node[1] === "replaceOptimsiticMessage" || node[1] === "replaceOptimisticMessage")) {
      messageID = String(node[3]);
    }

    if (node[0] === 5 && node[1] === "writeCTAIdToThreadsTable") {
      const candidate = node[2];
      if (Array.isArray(candidate) && candidate[0] === 19) {
        threadID = String(candidate[1]);
      }
    }

    for (const child of node) {
      walk(child);
    }
  }

  walk((payload as Record<string, Loose>)?.step);
  return { threadID, messageID };
}

function buildMentionData(msg: SendMessageObjectPayload, baseBody: string) {
  if (!Array.isArray(msg.mentions) || msg.mentions.length === 0) {
    return null;
  }

  const ids: string[] = [];
  const offsets: number[] = [];
  const lengths: number[] = [];
  const types: string[] = [];
  const seen = new Set<string>();
  let cursor = 0;

  for (const mention of msg.mentions) {
    const id = String(mention.id || "").trim();
    const rawTag = String(mention.tag || "");
    const displayName = rawTag.replace(/^@+/, "");
    if (!/^\d+$/.test(id) || !displayName) continue;
    const start = Number.isInteger(mention.fromIndex) ? Math.max(0, mention.fromIndex!) : cursor;

    let index = baseBody.indexOf(rawTag, start);
    let adjustment = 0;

    if (index === -1) {
      index = baseBody.indexOf(displayName, start);
    } else {
      adjustment = rawTag.length - displayName.length;
    }

    // Never fabricate a mention at offset zero when the tag is not in the body.
    if (index < 0) continue;

    const offset = index + adjustment;
    const key = `${id}:${offset}:${displayName.length}`;
    if (seen.has(key)) continue;
    seen.add(key);
    ids.push(id);
    offsets.push(offset);
    lengths.push(displayName.length);
    types.push(mention.type === "t" ? "t" : "p");
    cursor = offset + displayName.length;
  }

  if (ids.length === 0) return null;

  return {
    mention_ids: ids.join(","),
    mention_offsets: offsets.join(","),
    mention_lengths: lengths.join(","),
    mention_types: types.join(",")
  };
}

function coercePayload(input: SendMessagePayload): SendMessageObjectPayload {
  if (input == null) {
    return { body: "" };
  }

  if (typeof input === "string") {
    return { body: input };
  }

  if (typeof input === "object") {
    return input;
  }

  return { body: String(input) };
}

function isPreUploadedAttachmentTuple(value: Loose): value is [string, string | number] {
  return (
    Array.isArray(value) &&
    value.length >= 2 &&
    typeof value[0] === "string" &&
    (typeof value[1] === "string" || typeof value[1] === "number")
  );
}

export function createSendMessageCommand(deps: SendMessageCommandDeps) {
  const {
    ctx, defaultFuncs, uploadAttachment, generateOfflineThreadingID,
    generateThreadingID, generateTimestampRelative, getSignatureID, isReadableStream, logError
  } = deps;

  const sendNewConversationViaMercury = async (body: string, recipientID: string): Promise<SendMessageResult> => {
    if (!defaultFuncs?.post || !ctx.jar || !generateThreadingID || !generateTimestampRelative || !getSignatureID) {
      throw new Error("New conversation Mercury sender is not configured");
    }
    const authorID = String(ctx.i_userID || ctx.userID || "").trim();
    if (!authorID) throw new Error("New conversation sender identity is unavailable");
    const offlineThreadingID = generateOfflineThreadingID();
    const pageID = String(ctx.globalOptions?.pageID || "").trim();
    const form: Record<string, Loose> = {
      client: "mercury",
      action_type: "ma-type:user-generated-message",
      author: "fbid:" + (pageID || authorID),
      timestamp: Date.now(),
      timestamp_absolute: "Today",
      timestamp_relative: generateTimestampRelative(),
      timestamp_time_passed: "0",
      is_unread: false,
      is_cleared: false,
      is_forward: false,
      is_filtered_content: false,
      is_filtered_content_bh: false,
      is_filtered_content_account: false,
      is_filtered_content_quasar: false,
      is_filtered_content_invalid_app: false,
      is_spoof_warning: false,
      source: "source:chat:web",
      "source_tags[0]": "source:chat",
      body,
      html_body: false,
      ui_push_phase: "V3",
      status: "0",
      offline_threading_id: offlineThreadingID,
      message_id: offlineThreadingID,
      threading_id: generateThreadingID(String(ctx.clientID || "")),
      "ephemeral_ttl_mode:": "0",
      manual_retry_cnt: "0",
      has_attachment: false,
      signatureID: getSignatureID(),
      "specific_to_list[0]": "fbid:" + recipientID,
      "specific_to_list[1]": "fbid:" + (pageID || authorID),
      other_user_fbid: recipientID
    };
    if (pageID) {
      form["creator_info[creatorID]"] = authorID;
      form["creator_info[creatorType]"] = "direct_admin";
      form["creator_info[labelType]"] = "sent_message";
      form["creator_info[pageID]"] = pageID;
      form.request_user_id = pageID;
      form["creator_info[profileURI]"] = "https://www.facebook.com/profile.php?id=" + authorID;
    }
    const response = await defaultFuncs
      .post("https://www.facebook.com/messaging/send/", ctx.jar, form)
      .then(saveCookies(ctx.jar))
      .then(parseAndCheckLogin(ctx as Loose, defaultFuncs as Loose));
    if (!response || response.error) {
      throw new Error(String(response?.errorDescription || response?.error || "Facebook rejected the new conversation message"));
    }
    const actions = Array.isArray(response?.payload?.actions) ? response.payload.actions : [];
    const sentAction = [...actions].reverse().find((action: Loose) => action?.message_id || action?.mid);
    if (!sentAction) throw new Error("Facebook did not confirm the new conversation message");
    return {
      threadID: String(sentAction.thread_fbid || sentAction.threadID || recipientID),
      messageID: String(sentAction.message_id || sentAction.mid),
      timestamp: Number(sentAction.timestamp) || Date.now()
    };
  };

  const sendMessageOnce = async function sendMessage(
    msg: SendMessagePayload,
    threadID: string,
    callback?: NodeStyleCallback<SendMessageResult> | string,
    replyToMessage?: string,
    isNewConversation = false
  ): Promise<SendMessageResult> {
    if (typeof threadID === "function") {
      return (threadID as Loose as NodeStyleCallback<SendMessageResult>)({
        error: "Pass a threadID as a second argument."
      }) as Loose as SendMessageResult;
    }

    let cb: NodeStyleCallback<SendMessageResult> =
      typeof callback === "function"
        ? callback
        : ensureNodeCallback<SendMessageResult>();
    let explicitReplyTo = replyToMessage;

    if (typeof callback === "string" && !explicitReplyTo) {
      explicitReplyTo = callback;
      cb = ensureNodeCallback<SendMessageResult>();
    }

    if (ctx._checkpointActive) {
      const error = Object.assign(
        new Error("Outgoing message paused: Facebook checkpoint/challenge is active."),
        { code: "FCA_CHECKPOINT_ACTIVE" }
      );
      cb(error);
      throw error;
    }

    if (!threadID) {
      const error = { error: "threadID is required" };
      cb(error);
      throw error;
    }

    const normalized = coercePayload(msg);
    const payloadReplyTo = (normalized as Partial<ReplyPayload>).replyToMessage;
    const effectiveReplyTo = explicitReplyTo || payloadReplyTo;
    const bodyValue = "body" in normalized ? normalized.body : undefined;
    const baseBody = bodyValue != null ? String(bodyValue) : "";
    const stickerValue = "sticker" in normalized ? normalized.sticker : undefined;
    const emojiValue = "emoji" in normalized ? normalized.emoji : undefined;
    const emojiSizeValue = "emojiSize" in normalized ? normalized.emojiSize : undefined;
    const locationValue = "location" in normalized ? normalized.location : undefined;
    const attachmentValue = "attachment" in normalized ? normalized.attachment : undefined;
    const forwardAttachmentIdsValue =
      "forwardAttachmentIds" in normalized ? normalized.forwardAttachmentIds : undefined;

    const isPlainTextNewConversation = isNewConversation && baseBody.trim().length > 0 &&
      !attachmentValue && !stickerValue && !emojiValue && !locationValue &&
      !forwardAttachmentIdsValue && !effectiveReplyTo &&
      !(Array.isArray(normalized.mentions) && normalized.mentions.length > 0);
    if (isPlainTextNewConversation) {
      try {
        const result = await sendNewConversationViaMercury(baseBody, String(threadID));
        cb(undefined, result);
        return result;
      } catch (error) {
        logError?.("sendMessage.newConversation", error);
        cb(error);
        throw error;
      }
    }

    if (typeof ctx.wsReqNumber !== "number" || !Number.isSafeInteger(ctx.wsReqNumber)) ctx.wsReqNumber = 0;
    if (typeof ctx.wsTaskNumber !== "number" || !Number.isSafeInteger(ctx.wsTaskNumber)) ctx.wsTaskNumber = 0;
    const requestId = ++ctx.wsReqNumber;
    const sendTaskId = ++ctx.wsTaskNumber;
    const readTaskId = ++ctx.wsTaskNumber;
    const epoch = (BigInt(Date.now()) << 22n).toString();

    const payload0: Record<string, Loose> = {
      thread_id: String(threadID),
      otid: generateOfflineThreadingID(),
      source: 2097153,
      send_type: 1,
      sync_group: 1,
      mark_thread_read: 1,
      text: baseBody === "" ? null : baseBody,
      initiating_source: 0,
      skip_url_preview_gen: 0,
      text_has_links: hasLinks(baseBody) ? 1 : 0,
      multitab_env: 0,
      metadata_dataclass: JSON.stringify({ media_accessibility_metadata: { alt_text: null } })
    };

    if (stickerValue) {
      payload0.send_type = 2;
      payload0.sticker_id = stickerValue;
    }

    if (emojiValue) {
      payload0.send_type = 1;
      payload0.text = emojiValue;
      payload0.hot_emoji_size = toEmojiSize(emojiSizeValue);
    }

    if (locationValue && locationValue.latitude != null && locationValue.longitude != null) {
      payload0.send_type = 1;
      payload0.location_data = {
        coordinates: {
          latitude: locationValue.latitude,
          longitude: locationValue.longitude
        },
        is_current_location: Boolean(locationValue.current),
        is_live_location: Boolean(locationValue.live)
      };
    }

    if (effectiveReplyTo) {
      payload0.reply_metadata = {
        reply_source_id: effectiveReplyTo,
        reply_source_type: 1,
        reply_type: 0
      };
    }

    if (attachmentValue) {
      payload0.send_type = 3;
      if (payload0.text === "") {
        payload0.text = null;
      }

      payload0.attachment_fbids = [];

      const list: SendMessageAttachment[] =
        Array.isArray(attachmentValue) && !isPreUploadedAttachmentTuple(attachmentValue)
          ? (attachmentValue as SendMessageAttachment[])
          : [attachmentValue as SendMessageAttachment];

      const idsFromPairs: string[] = [];
      const uploadInputs: StreamAttachment[] = [];

      for (const item of list) {
        if (isPreUploadedAttachmentTuple(item)) {
          idsFromPairs.push(String(item[1]));
          continue;
        }

        if (Buffer.isBuffer(item) || isReadableStream(item)) {
          uploadInputs.push(item as StreamAttachment);
        }
      }

      if (idsFromPairs.length) {
        (payload0.attachment_fbids as string[]).push(...idsFromPairs);
      }

      if (Array.isArray(forwardAttachmentIdsValue) && forwardAttachmentIdsValue.length > 0) {
        (payload0.attachment_fbids as string[]).push(...forwardAttachmentIdsValue.map(String));
      }

      if (uploadInputs.length) {
        try {
          const uploaded = await uploadAttachment(uploadInputs);
          for (const file of uploaded) {
            const key = Object.keys(file)[0];
            (payload0.attachment_fbids as string[]).push(String(file[key]));
          }
        } catch (error) {
          logError?.("uploadAttachment", error);
          cb(error);
          throw error;
        }
      }
    }

    // Apply mentions after attachment normalization so text metadata is retained
    // on the same SendMessageTask as attachment_fbids.
    const mentionData = buildMentionData(normalized, baseBody);
    if (mentionData) payload0.mention_data = mentionData;

    const content: Record<string, Loose> = {
      app_id: "2220391788200892",
      payload: {
        tasks: [
          {
            label: "46",
            payload: payload0,
            queue_name: String(threadID),
            task_id: sendTaskId,
            failure_count: null
          },
          {
            label: "21",
            payload: {
              thread_id: String(threadID),
              last_read_watermark_ts: Date.now(),
              sync_group: 1
            },
            queue_name: String(threadID),
            task_id: readTaskId,
            failure_count: null
          }
        ],
        epoch_id: epoch,
        version_id: "24804310205905615",
        data_trace_id: `#${Buffer.from(String(Math.random())).toString("base64").replace(/=+$/g, "")}`
      },
      request_id: requestId,
      type: 3
    };

    (content.payload as Record<string, Loose>).tasks = ((content.payload as Record<string, Loose>).tasks as Loose[]).map(
      (task) => ({
        ...(task as Record<string, Loose>),
        payload: JSON.stringify((task as Record<string, Loose>).payload)
      })
    );

    content.payload = JSON.stringify(content.payload);

    try {
      const result = await publishLsRequestWithAck<SendMessageResult>({
        client: ctx.mqttClient || null,
        content,
        requestId,
        extract: (message) => {
          const { threadID: ackThreadID, messageID } = extractIdsFromPayload(message.payload);
          return {
            body: baseBody || null,
            messageID,
            threadID: ackThreadID
          };
        }
      });

      cb(undefined, result);
      return result;
    } catch (error) {
      logError?.("sendMessage", error);
      cb(error);
      throw error;
    }
  };

  return async function sendMessageWithIdempotency(
    msg: SendMessagePayload,
    threadID: string,
    callback?: NodeStyleCallback<SendMessageResult> | string,
    replyToMessage?: string,
    isNewConversation = false
  ): Promise<SendMessageResult> {
    const idempotencyKey =
      msg && typeof msg === "object" && "idempotencyKey" in msg
        ? String((msg as Record<string, Loose>).idempotencyKey || "").trim()
        : "";

    // Without an explicit key, preserve the original one-call/one-send behavior.
    if (!idempotencyKey) {
      return sendMessageOnce(msg, threadID, callback, replyToMessage, isNewConversation);
    }

    const scopedKey = String(threadID || "") + ":" + idempotencyKey;
    const existing = inFlightSendActions.get(scopedKey);
    if (existing) {
      // A repeated call for the same logical action joins the in-flight operation.
      if (typeof callback === "function") {
        existing.then((result) => callback(undefined, result), (error) => callback(error));
      }
      return existing;
    }

    const operation = sendMessageOnce(msg, threadID, callback, replyToMessage, isNewConversation);
    inFlightSendActions.set(scopedKey, operation);
    try {
      return await operation;
    } finally {
      if (inFlightSendActions.get(scopedKey) === operation) {
        inFlightSendActions.delete(scopedKey);
      }
    }
  };
}
