import { createLegacyPromise } from "../../../compat/legacy-promise";
import { postGraphqlBatch } from "../../../transport/http/graphql";
import formatMod from "../../../utils/format";
import { extractReplyMetadata } from "../../../utils/format/reply-metadata";
import { parseAndCheckLogin, saveCookies } from "../../../utils/client";

const { getAdminTextMessageType, formatHistoryMessage } = formatMod;

function getExtension(originalExtension: Loose, filename = "") {
  if (originalExtension) {
    return originalExtension;
  }

  const extension = filename.split(".").pop();
  if (extension === filename) {
    return "";
  }

  return extension;
}

function formatAttachmentsGraphQLResponse(attachment: Loose) {
  switch (attachment.__typename) {
    case "MessageImage":
      return {
        type: "photo",
        ID: attachment.legacy_attachment_id,
        filename: attachment.filename,
        original_extension: getExtension(attachment.original_extension, attachment.filename),
        thumbnailUrl: attachment.thumbnail.uri,
        previewUrl: attachment.preview.uri,
        previewWidth: attachment.preview.width,
        previewHeight: attachment.preview.height,
        largePreviewUrl: attachment.large_preview.uri,
        largePreviewHeight: attachment.large_preview.height,
        largePreviewWidth: attachment.large_preview.width,
        url: attachment.large_preview.uri,
        width: attachment.large_preview.width,
        height: attachment.large_preview.height,
        name: attachment.filename,
        attributionApp: attachment.attribution_app
          ? {
            attributionAppID: attachment.attribution_app.id,
            name: attachment.attribution_app.name,
            logo: attachment.attribution_app.square_logo
          }
          : null
      };
    case "MessageAnimatedImage":
      return {
        type: "animated_image",
        ID: attachment.legacy_attachment_id,
        filename: attachment.filename,
        original_extension: getExtension(attachment.original_extension, attachment.filename),
        previewUrl: attachment.preview_image.uri,
        previewWidth: attachment.preview_image.width,
        previewHeight: attachment.preview_image.height,
        url: attachment.animated_image.uri,
        width: attachment.animated_image.width,
        height: attachment.animated_image.height,
        thumbnailUrl: attachment.preview_image.uri,
        name: attachment.filename,
        facebookUrl: attachment.animated_image.uri,
        rawGifImage: attachment.animated_image.uri,
        animatedGifUrl: attachment.animated_image.uri,
        animatedGifPreviewUrl: attachment.preview_image.uri,
        animatedWebpUrl: attachment.animated_image.uri,
        animatedWebpPreviewUrl: attachment.preview_image.uri,
        attributionApp: attachment.attribution_app
          ? {
            attributionAppID: attachment.attribution_app.id,
            name: attachment.attribution_app.name,
            logo: attachment.attribution_app.square_logo
          }
          : null
      };
    case "MessageVideo":
      return {
        type: "video",
        ID: attachment.legacy_attachment_id,
        filename: attachment.filename,
        original_extension: getExtension(attachment.original_extension, attachment.filename),
        duration: attachment.playable_duration_in_ms,
        thumbnailUrl: attachment.large_image.uri,
        previewUrl: attachment.large_image.uri,
        previewWidth: attachment.large_image.width,
        previewHeight: attachment.large_image.height,
        url: attachment.playable_url,
        width: attachment.original_dimensions.x,
        height: attachment.original_dimensions.y,
        videoType: attachment.video_type.toLowerCase()
      };
    case "MessageFile":
      return {
        type: "file",
        ID: attachment.message_file_fbid,
        filename: attachment.filename,
        original_extension: getExtension(attachment.original_extension, attachment.filename),
        url: attachment.url,
        isMalicious: attachment.is_malicious,
        contentType: attachment.content_type,
        name: attachment.filename,
        mimeType: "",
        fileSize: -1
      };
    case "MessageAudio":
      return {
        type: "audio",
        ID: attachment.url_shimhash,
        filename: attachment.filename,
        original_extension: getExtension(attachment.original_extension, attachment.filename),
        duration: attachment.playable_duration_in_ms,
        audioType: attachment.audio_type,
        url: attachment.playable_url,
        isVoiceMail: attachment.is_voicemail
      };
    default:
      return {
        error: `Don't know about attachment type ${attachment.__typename}`
      };
  }
}

function formatExtensibleAttachment(attachment: Loose) {
  if (!attachment.story_attachment) {
    return { error: "Don't know what to do with extensible_attachment." };
  }

  return {
    type: "share",
    ID: attachment.legacy_attachment_id,
    url: attachment.story_attachment.url,
    title: attachment.story_attachment.title_with_entities.text,
    description:
      attachment.story_attachment.description &&
      attachment.story_attachment.description.text,
    source:
      attachment.story_attachment.source == null
        ? null
        : attachment.story_attachment.source.text,
    image:
      attachment.story_attachment.media == null
        ? null
        : attachment.story_attachment.media.animated_image == null &&
          attachment.story_attachment.media.image == null
          ? null
          : (
            attachment.story_attachment.media.animated_image ||
            attachment.story_attachment.media.image
          ).uri,
    width:
      attachment.story_attachment.media == null
        ? null
        : attachment.story_attachment.media.animated_image == null &&
          attachment.story_attachment.media.image == null
          ? null
          : (
            attachment.story_attachment.media.animated_image ||
            attachment.story_attachment.media.image
          ).width,
    height:
      attachment.story_attachment.media == null
        ? null
        : attachment.story_attachment.media.animated_image == null &&
          attachment.story_attachment.media.image == null
          ? null
          : (
            attachment.story_attachment.media.animated_image ||
            attachment.story_attachment.media.image
          ).height,
    playable:
      attachment.story_attachment.media == null
        ? null
        : attachment.story_attachment.media.is_playable,
    duration:
      attachment.story_attachment.media == null
        ? null
        : attachment.story_attachment.media.playable_duration_in_ms,
    playableUrl:
      attachment.story_attachment.media == null
        ? null
        : attachment.story_attachment.media.playable_url,
    subattachments: attachment.story_attachment.subattachments,
    properties: attachment.story_attachment.properties.reduce(
      (obj: Record<string, Loose>, current: Loose) => {
        obj[current.key] = current.value.text;
        return obj;
      },
      {} as Record<string, Loose>
    ),
    animatedImageSize: "",
    facebookUrl: "",
    styleList: "",
    target: "",
    thumbnailUrl:
      attachment.story_attachment.media == null
        ? null
        : attachment.story_attachment.media.animated_image == null &&
          attachment.story_attachment.media.image == null
          ? null
          : (
            attachment.story_attachment.media.animated_image ||
            attachment.story_attachment.media.image
          ).uri,
    thumbnailWidth:
      attachment.story_attachment.media == null
        ? null
        : attachment.story_attachment.media.animated_image == null &&
          attachment.story_attachment.media.image == null
          ? null
          : (
            attachment.story_attachment.media.animated_image ||
            attachment.story_attachment.media.image
          ).width,
    thumbnailHeight:
      attachment.story_attachment.media == null
        ? null
        : attachment.story_attachment.media.animated_image == null &&
          attachment.story_attachment.media.image == null
          ? null
          : (
            attachment.story_attachment.media.animated_image ||
            attachment.story_attachment.media.image
          ).height
  };
}

function formatReactionsGraphQL(reaction: Loose) {
  return {
    reaction: reaction.reaction,
    userID: reaction.user.id
  };
}

function formatEventData(event: Loose) {
  if (event == null) {
    return {};
  }

  switch (event.__typename) {
    case "ThemeColorExtensibleMessageAdminText":
      return { color: event.theme_color };
    case "ThreadNicknameExtensibleMessageAdminText":
      return { nickname: event.nickname, participantID: event.participant_id };
    case "ThreadIconExtensibleMessageAdminText":
      return { threadIcon: event.thread_icon };
    case "InstantGameUpdateExtensibleMessageAdminText":
      return {
        gameID: event.game == null ? null : event.game.id,
        update_type: event.update_type,
        collapsed_text: event.collapsed_text,
        expanded_text: event.expanded_text,
        instant_game_update_data: event.instant_game_update_data
      };
    case "GameScoreExtensibleMessageAdminText":
      return { game_type: event.game_type };
    case "RtcCallLogExtensibleMessageAdminText":
      return {
        event: event.event,
        is_video_call: event.is_video_call,
        server_info_data: event.server_info_data
      };
    case "GroupPollExtensibleMessageAdminText":
      return {
        event_type: event.event_type,
        total_count: event.total_count,
        question: event.question
      };
    case "AcceptPendingThreadExtensibleMessageAdminText":
      return {
        accepter_id: event.accepter_id,
        requester_id: event.requester_id
      };
    case "ConfirmFriendRequestExtensibleMessageAdminText":
      return {
        friend_request_recipient: event.friend_request_recipient,
        friend_request_sender: event.friend_request_sender
      };
    case "AddContactExtensibleMessageAdminText":
      return {
        contact_added_id: event.contact_added_id,
        contact_adder_id: event.contact_adder_id
      };
    case "AdExtensibleMessageAdminText":
      return {
        ad_client_token: event.ad_client_token,
        ad_id: event.ad_id,
        ad_preferences_link: event.ad_preferences_link,
        ad_properties: event.ad_properties
      };
    case "ParticipantJoinedGroupCallExtensibleMessageAdminText":
    case "ThreadEphemeralTtlModeExtensibleMessageAdminText":
    case "StartedSharingVideoExtensibleMessageAdminText":
    case "LightweightEventCreateExtensibleMessageAdminText":
    case "LightweightEventNotifyExtensibleMessageAdminText":
    case "LightweightEventNotifyBeforeEventExtensibleMessageAdminText":
    case "LightweightEventUpdateTitleExtensibleMessageAdminText":
    case "LightweightEventUpdateTimeExtensibleMessageAdminText":
    case "LightweightEventUpdateLocationExtensibleMessageAdminText":
    case "LightweightEventDeleteExtensibleMessageAdminText":
      return {};
    default:
      return {
        error: `Don't know what to with event data type ${event.__typename}`
      };
  }
}

export function formatMessagesGraphQLResponse(data: Loose, fallbackThreadID?: string) {
  // Facebook's batch response can add multiple data/o0 wrappers. Walk the
  // response envelope instead of assuming a fixed nesting depth.
  const connectionKeys = [
    "messages", "messageConnection", "message_connection",
    "messagesConnection", "messages_connection",
    "message_list", "messageList", "thread_messages", "threadMessages",
    "messages_page", "messagesPage", "message_nodes", "messageNodes",
    "message_edges", "messageEdges", "history_messages", "historyMessages",
    "history", "items", "results"
  ];
  const isMessageNode = (entry: Loose): boolean =>
    Boolean(entry && typeof entry === "object" && (
      (typeof entry.__typename === "string" && /Message/i.test(entry.__typename)) ||
      entry.message_id != null || entry.messageID != null || entry.messageId != null ||
      entry.message?.text != null || entry.message_sender?.id != null ||
      entry.sender?.id != null || entry.sender_id != null ||
      (entry.id != null && (
        entry.text != null || entry.body != null || entry.snippet != null ||
        entry.timestamp_precise != null || entry.timestamp != null
      ))
    ));
  const normalizeMessageEntries = (entries: Loose): Loose[] | null => {
    const arrays: Loose[] = [];
    if (Array.isArray(entries)) arrays.push(entries);
    else if (entries && typeof entries === "object") {
      for (const candidate of [
        entries.nodes, entries.edges, entries.data, entries.messages,
        entries.items, entries.results, entries.list,
        entries.edges?.nodes, entries.nodes?.edges,
        entries.connection?.nodes, entries.connection?.edges,
        entries.page?.nodes, entries.page?.edges
      ]) if (Array.isArray(candidate)) arrays.push(candidate);
    }
    for (const array of arrays) {
      const normalized = array.map((entry: Loose) => entry?.node || entry).filter(Boolean);
      if (normalized.length === 0 || normalized.some(isMessageNode)) return normalized;
    }
    return null;
  };
  const queue: Array<{ value: Loose; path: string; depth: number }> = [
    { value: data, path: "$", depth: 0 }
  ];
  const visited = new Set<Loose>();
  const candidates: Array<{ value: Loose; path: string }> = [];
  const looseConnections: Array<{ value: Loose; rows: Loose[]; path: string }> = [];
  const diagnosticRoots: string[] = [];
  const diagnosticShapes: string[] = [];
  let visitedCount = 0;

  while (queue.length > 0 && visitedCount < 10000) {
    const current = queue.shift()!;
    const value = current.value;
    if (current.depth > 24 || value == null) continue;
    if (typeof value === "string") {
      const trimmed = value.trim();
      // Some Facebook batch envelopes embed an anti-XSSI-prefixed JSON body
      // inside o0.data instead of returning the decoded object directly.
      const embedded = trimmed.replace(
        /^(?:for\s*\(\s*;;\s*\)\s*;|while\s*\(\s*1\s*\)\s*;|\)\]\}',?\s*)/,
        ""
      ).trim();
      if ((embedded.startsWith("{") && embedded.endsWith("}")) || (embedded.startsWith("[") && embedded.endsWith("]"))) {
        try { queue.push({ value: JSON.parse(embedded), path: current.path + ".<json>", depth: current.depth + 1 }); } catch { /* Ignore ordinary string fields. */ }
      }
      continue;
    }
    if (typeof value !== "object" || visited.has(value)) continue;
    visited.add(value);
    visitedCount++;
    if (current.depth === 0) diagnosticRoots.push(...Object.keys(value).slice(0, 20));
    if (current.depth <= 3 && diagnosticShapes.length < 16) {
      diagnosticShapes.push(
        current.path + "{" + Object.keys(value).slice(0, 12).join(",") + "}"
      );
    }

    const candidateKey = [
      "message_thread", "message_thread_v2", "messageThread", "messageThreadV2"
    ].find((key) =>
      (value as Loose)[key] && typeof (value as Loose)[key] === "object" &&
      !Array.isArray((value as Loose)[key])
    );
    const candidate = candidateKey ? (value as Loose)[candidateKey] : undefined;
    if (candidate && typeof candidate === "object" && !Array.isArray(candidate)) {
      candidates.push({ value: candidate, path: current.path + "." + candidateKey });
      if ((candidate as Loose).thread_key && (candidate as Loose).messages != null) break;
    }

    const hasThreadKey = Boolean((value as Loose).thread_key || (value as Loose).threadKey);
    const hasMessages = connectionKeys.some((key) => (value as Loose)[key] != null);
    if (hasThreadKey && hasMessages && !candidates.some(({ value: found }) => found === value)) {
      candidates.push({ value, path: current.path });
    }

    // Some current Messenger responses expose the message connection directly
    // under o0.data without a message_thread wrapper. Accept only recognizable
    // message rows; the request's thread ID supplies the missing identity.
    for (const key of connectionKeys) {
      const connection = (value as Loose)[key];
      if (connection == null) continue;
      const rows = normalizeMessageEntries(connection);
      if (rows && (rows.length === 0 || rows.some(isMessageNode))) {
        looseConnections.push({ value: connection, rows, path: current.path + "." + key });
      }
    }

    const entries = Array.isArray(value)
      ? value.map((entry, index) => [String(index), entry] as const)
      : Object.entries(value as Record<string, Loose>);
    for (const [key, child] of entries) {
      if (Array.isArray(child)) {
        const rows = normalizeMessageEntries(child);
        // Facebook has changed the name and placement of the message connection
        // more than once. Accept an otherwise-unlabelled array only when its
        // entries have a recognizable Messenger message shape.
        if (rows && rows.length > 0 && rows.some(isMessageNode)) {
          looseConnections.push({ value: child, rows, path: current.path + "." + key });
        }
      }
      if (child && typeof child === "object" && current.depth < 24) {
        queue.push({ value: child, path: current.path + "." + key, depth: current.depth + 1 });
      }
    }
  }

  const completeThread = candidates.find(({ value }) =>
    ((value as Loose).thread_key || (value as Loose).threadKey) &&
    connectionKeys.some((key) => (value as Loose)[key] != null)
  )?.value;
  const looseConnection = looseConnections.find(({ rows }) => rows.length > 0) ||
    (fallbackThreadID ? looseConnections[0] : undefined);
  const selectedThread = completeThread ||
    (looseConnection && fallbackThreadID
      ? { thread_key: { thread_fbid: fallbackThreadID }, messages: looseConnection.value }
      : candidates[0]?.value);
  const selectedThreadKey = selectedThread?.thread_key || selectedThread?.threadKey;
  const messageThread = selectedThread && !selectedThreadKey && fallbackThreadID
    ? { ...selectedThread, thread_key: { thread_fbid: fallbackThreadID } }
    : selectedThread;
  const messageConnection = messageThread
    ? connectionKeys.map((key) => messageThread[key]).find((value) => value != null) ?? looseConnection?.value
    : looseConnection?.value;
  const messageNodes = normalizeMessageEntries(messageConnection);
  if (!messageThread || !Array.isArray(messageNodes)) {
    const rootKeys = [...new Set(diagnosticRoots)].slice(0, 20).join(",");
    const threadKeys = messageThread ? Object.keys(messageThread).slice(0, 16).join(",") : "missing";
    const messageKeys = messageConnection && typeof messageConnection === "object"
      ? Object.keys(messageConnection).slice(0, 16).join(",")
      : String(messageConnection);
    const candidatePaths = candidates.map(({ path }) => path).slice(0, 5).join(",");
    const shape = diagnosticShapes.slice(0, 10).join("|");
    throw new Error(
      "getThreadHistory: invalid message_thread response (unsupported Facebook response envelope; roots: " +
      rootKeys.slice(0, 120) + "; thread: " + threadKeys + "; messages: " + messageKeys +
      "; candidates: " + (candidatePaths || "none") + "; shape: " + shape.slice(0, 500) + ")"
    );
  }
  const threadKey = messageThread.thread_key || messageThread.threadKey || {};
  const threadID = threadKey.thread_fbid || threadKey.other_user_id ||
    threadKey.threadFbid || threadKey.otherUserId || fallbackThreadID;
  if (!threadID) {
    throw new Error("getThreadHistory: Facebook response did not include a conversation ID");
  }

  return messageNodes.map((message: Loose) => {
    switch (message.__typename) {
      case "UserMessage": {
        const messageText = message.message?.text ?? message.message_text ?? message.text ?? "";
        const senderID = message.message_sender?.id ?? message.sender?.id ?? message.sender_id ?? "";
        let maybeStickerAttachment;
        if (message.sticker) {
          maybeStickerAttachment = [
            {
              type: "sticker",
              ID: message.sticker.id,
              url: message.sticker.url,
              packID: message.sticker.pack ? message.sticker.pack.id : null,
              spriteUrl: message.sticker.sprite_image,
              spriteUrl2x: message.sticker.sprite_image_2x,
              width: message.sticker.width,
              height: message.sticker.height,
              caption: message.snippet,
              description: message.sticker.label,
              frameCount: message.sticker.frame_count,
              frameRate: message.sticker.frame_rate,
              framesPerRow: message.sticker.frames_per_row,
              framesPerCol: message.sticker.frames_per_col,
              stickerID: message.sticker.id,
              spriteURI: message.sticker.sprite_image,
              spriteURI2x: message.sticker.sprite_image_2x
            }
          ];
        }

        const mentionsObj: Record<string, string> = {};
        if (message.message?.text != null && Array.isArray(message.message.ranges)) {
          message.message.ranges.forEach((entry: Loose) => {
            const entityID = entry?.entity?.id;
            if (entityID != null) {
              mentionsObj[String(entityID)] = message.message.text.substr(entry.offset, entry.length);
            }
          });
        }

        return {
          type: "message",
          attachments: maybeStickerAttachment
            ? maybeStickerAttachment
            : message.blob_attachments && message.blob_attachments.length > 0
              ? message.blob_attachments.map(formatAttachmentsGraphQLResponse)
              : message.extensible_attachment
                ? [formatExtensibleAttachment(message.extensible_attachment)]
                : [],
          body: messageText,
          isGroup: messageThread.thread_type === "GROUP",
          messageID: message.message_id ?? message.id,
          senderID,
          threadID,
          timestamp: message.timestamp_precise,
          mentions: mentionsObj,
          isUnread: message.unread,
          messageReactions: Array.isArray(message.message_reactions)
            ? message.message_reactions.filter((reaction: Loose) => reaction?.user?.id != null).map(formatReactionsGraphQL)
            : null,
          isSponsored: message.is_sponsored,
          snippet: message.snippet,
          replyMetadata: extractReplyMetadata(message)
        };
      }
      case "ThreadNameMessage":
        return {
          type: "event",
          messageID: message.message_id,
          threadID,
          isGroup: messageThread.thread_type === "GROUP",
          senderID: message.message_sender.id,
          timestamp: message.timestamp_precise,
          eventType: "change_thread_name",
          snippet: message.snippet,
          eventData: { threadName: message.thread_name },
          author: message.message_sender.id,
          logMessageType: "log:thread-name",
          logMessageData: { name: message.thread_name }
        };
      case "ThreadImageMessage":
        return {
          type: "event",
          messageID: message.message_id,
          threadID,
          isGroup: messageThread.thread_type === "GROUP",
          senderID: message.message_sender.id,
          timestamp: message.timestamp_precise,
          eventType: "change_thread_image",
          snippet: message.snippet,
          eventData:
            message.image_with_metadata == null
              ? {}
              : {
                threadImage: {
                  attachmentID: message.image_with_metadata.legacy_attachment_id,
                  width: message.image_with_metadata.original_dimensions.x,
                  height: message.image_with_metadata.original_dimensions.y,
                  url: message.image_with_metadata.preview.uri
                }
              },
          logMessageType: "log:thread-icon",
          logMessageData: {
            thread_icon: message.image_with_metadata
              ? message.image_with_metadata.preview.uri
              : null
          }
        };
      case "ParticipantLeftMessage":
        return {
          type: "event",
          messageID: message.message_id,
          threadID,
          isGroup: messageThread.thread_type === "GROUP",
          senderID: message.message_sender.id,
          timestamp: message.timestamp_precise,
          eventType: "remove_participants",
          snippet: message.snippet,
          eventData: {
            participantsRemoved: message.participants_removed.map((participant: Loose) => participant.id)
          },
          logMessageType: "log:unsubscribe",
          logMessageData: {
            leftParticipantFbId: message.participants_removed.map((participant: Loose) => participant.id)
          }
        };
      case "ParticipantsAddedMessage":
        return {
          type: "event",
          messageID: message.message_id,
          threadID,
          isGroup: messageThread.thread_type === "GROUP",
          senderID: message.message_sender.id,
          timestamp: message.timestamp_precise,
          eventType: "add_participants",
          snippet: message.snippet,
          eventData: {
            participantsAdded: message.participants_added.map((participant: Loose) => participant.id)
          },
          logMessageType: "log:subscribe",
          logMessageData: {
            addedParticipants: message.participants_added.map((participant: Loose) => participant.id)
          }
        };
      case "VideoCallMessage":
        return {
          type: "event",
          messageID: message.message_id,
          threadID,
          isGroup: messageThread.thread_type === "GROUP",
          senderID: message.message_sender.id,
          timestamp: message.timestamp_precise,
          eventType: "video_call",
          snippet: message.snippet,
          logMessageType: "other"
        };
      case "VoiceCallMessage":
        return {
          type: "event",
          messageID: message.message_id,
          threadID,
          isGroup: messageThread.thread_type === "GROUP",
          senderID: message.message_sender.id,
          timestamp: message.timestamp_precise,
          eventType: "voice_call",
          snippet: message.snippet,
          logMessageType: "other"
        };
      case "GenericAdminTextMessage":
        return {
          type: "event",
          messageID: message.message_id,
          threadID,
          isGroup: messageThread.thread_type === "GROUP",
          senderID: message.message_sender.id,
          timestamp: message.timestamp_precise,
          snippet: message.snippet,
          eventType: message.extensible_message_admin_text_type.toLowerCase(),
          eventData: formatEventData(message.extensible_message_admin_text),
          logMessageType: getAdminTextMessageType(message.extensible_message_admin_text_type),
          logMessageData: message.extensible_message_admin_text
        };
      default:
        return { error: `Don't know about message type ${message.__typename}` };
    }
  });
}

export interface GetThreadHistoryQueryDeps {
  defaultFuncs: {
    post: (url: string, jar: Loose, form?: Record<string, Loose>) => Promise<Loose>;
  };
  api?: Loose;
  ctx: {
    jar: Loose;
    userID?: string;
    globalOptions?: { pageID?: string };
  };
  logError?: (scope: string, error: Loose) => void;
}

function isFacebookHistoryRateLimit(error: Loose): boolean {
  const parts = [
    error?.message,
    error?.error,
    error?.error_description,
    error?.errorSummary,
    error?.code,
    error?.error_code,
    error?.cause
  ];
  let detail = parts.filter((value) => value != null).map((value) =>
    typeof value === "string" ? value : JSON.stringify(value)
  ).join(" ");
  if (!detail && error != null) {
    try { detail = JSON.stringify(error); } catch { detail = String(error); }
  }
  return /1675004|rate.?limit|too many requests|throttl/i.test(detail);
}

export function createGetThreadHistoryQuery(deps: GetThreadHistoryQueryDeps) {
  const { defaultFuncs, api = {}, ctx, logError } = deps;
  // A Facebook history rate-limit response is account/session-wide. Do not
  // amplify it with alternate GraphQL documents or Mercury fallback requests.
  let historyRateLimitedUntil = 0;
  const HISTORY_RATE_LIMIT_COOLDOWN_MS = 60_000;

  const requestMercuryHistory = async (threadID: string, amount: number, timestamp: Loose): Promise<Loose[]> => {
    let userLookup: Loose = {};
    if (typeof api.getUserInfo === "function") {
      try { userLookup = await api.getUserInfo(threadID); } catch { userLookup = {}; }
    }
    const isKnownUser = !!userLookup && typeof userLookup === "object" && Object.keys(userLookup).length > 0;
    const firstKey = isKnownUser ? "user_ids" : "thread_fbids";
    const keyOrder = [firstKey, firstKey === "user_ids" ? "thread_fbids" : "user_ids"];
    let emptyResponseCount = 0;
    let lastError: Loose = null;
    for (const key of keyOrder) {
      try {
        const form: Record<string, Loose> = {
          client: "mercury",
          [`messages[${key}][${threadID}][offset]`]: 0,
          [`messages[${key}][${threadID}][timestamp]`]: timestamp == null ? "" : timestamp,
          [`messages[${key}][${threadID}][limit]`]: amount
        };
        if (ctx.globalOptions?.pageID) form.request_user_id = ctx.globalOptions.pageID;
        const response = await defaultFuncs
          .post("https://www.facebook.com/ajax/mercury/thread_info.php", ctx.jar, form)
          .then(saveCookies(ctx.jar))
          .then(parseAndCheckLogin(ctx as Loose, defaultFuncs as Loose));
        if (!response || response.error) {
          const detail = response?.errorDescription || response?.errorSummary ||
            (response?.error && typeof response.error === "object"
              ? JSON.stringify(response.error)
              : response?.error);
          throw new Error("Mercury thread history failed for " + key + ": " +
            String(detail || "Facebook returned an error").slice(0, 240));
        }
        if (!response.payload || typeof response.payload !== "object") {
          const responseKeys = response && typeof response === "object"
            ? Object.keys(response).slice(0, 16).join(",")
            : typeof response;
          lastError = new Error(
            "Mercury thread history returned no payload for " + key + " (response keys: " + responseKeys + ")"
          );
          continue;
        }
        const actions: Loose[] = Array.isArray(response.payload.actions) ? response.payload.actions : [];
        if (actions.length === 0) {
          emptyResponseCount += 1;
          continue;
        }
        const senderIDs = [...new Set(actions.map((action) =>
          String(action?.author || action?.sender_fbid || action?.senderID || "").split(":").pop() || ""
        ).filter(Boolean))];
        let senderProfiles: Loose = {};
        if (senderIDs.length > 0 && typeof api.getUserInfo === "function") {
          try { senderProfiles = await api.getUserInfo(senderIDs); } catch { senderProfiles = {}; }
        }
        for (const action of actions) {
          const author = String(action?.author || action?.sender_fbid || action?.senderID || "");
          const senderID = author.split(":").pop() || "";
          action.sender_name = senderProfiles?.[senderID]?.name ||
            senderProfiles?.[senderID]?.fullName || action.sender_name || "Facebook User";
          action.sender_fbid = author || senderID;
          delete action.author;
        }
        return actions.map((action) => formatHistoryMessage(action));
      } catch (error) {
        lastError = error;
      }
    }
    if (emptyResponseCount === keyOrder.length) return [];
    throw lastError || new Error("Mercury thread history could not be retrieved");
  };

  return function getThreadHistoryGraphQL(
    threadID: Loose,
    amount: Loose,
    timestamp: Loose,
    callback?: (err: Loose, data?: Loose) => void
  ) {
    const { callback: cb, promise } = createLegacyPromise<Loose>(callback, []);
    if (threadID == null || String(threadID).trim() === "") {
      cb(new Error("getThreadHistory: threadID is required"));
      return promise;
    }
    if (!Number.isInteger(amount) || Number(amount) <= 0) {
      cb(new Error("getThreadHistory: amount must be a positive integer"));
      return promise;
    }
    if (timestamp != null && (!Number.isFinite(Number(timestamp)) || !Number.isInteger(Number(timestamp)))) {
      cb(new Error("getThreadHistory: timestamp must be an integer or null"));
      return promise;
    }
    if (Date.now() < historyRateLimitedUntil) {
      cb(new Error("getThreadHistory: Facebook history rate limit cooldown is active; retry later"));
      return promise;
    }

    const requestHistory = (docId: string, loadReadReceipts: boolean) =>
      postGraphqlBatch({
        defaultFuncs,
        ctx,
        form: {
          av: ctx.userID,
          // Keep the exact GraphQL batch form used by the working EryXen
          // FCA implementation. Extra top-level batch metadata is not part
          // of this endpoint's accepted request contract.
          queries: JSON.stringify({
            o0: {
              doc_id: docId,
              query_params: {
                id: threadID,
                message_limit: amount,
                load_messages: 1,
                load_read_receipts: loadReadReceipts,
                ...(timestamp == null ? {} : { before: timestamp })
              }
            }
          })
        }
      }).then((resData: Loose) => {
        if (resData?.error) throw resData;
        if (!Array.isArray(resData) || resData.length < 2) {
          throw new Error("getThreadHistory: invalid GraphQL batch response");
        }
        const tail = resData[resData.length - 1];
        const errorCount = Number(tail?.error_results ?? 0);
        const failedCount = Number(tail?.failed_results ?? 0);
        const hasBatchStatus = tail?.error_results != null || tail?.successful_results != null ||
          tail?.failed_results != null;
        if (!tail || errorCount > 0 || failedCount > 0 || !hasBatchStatus) {
          const operation = resData[0]?.o0 || resData[0] || {};
          const operationErrors = operation?.errors ?? operation?.error ?? null;
          const summary = JSON.stringify({
            operationErrors,
            successful_results: tail?.successful_results,
            error_results: tail?.error_results,
            failed_results: tail?.failed_results,
            tailError: tail?.error,
            tailErrors: tail?.errors
          });
          throw new Error("getThreadHistory: GraphQL batch reported an error (" + summary.slice(0, 900) + ")");
        }
        return formatMessagesGraphQLResponse(resData[0], String(threadID));
      });

    requestHistory("1498317363570230", false)
      .catch((primaryError: Loose) => {
        if (isFacebookHistoryRateLimit(primaryError)) {
          historyRateLimitedUntil = Date.now() + HISTORY_RATE_LIMIT_COOLDOWN_MS;
          logError?.("getThreadHistoryGraphQL.rateLimit", primaryError);
          throw primaryError;
        }
        const message = String(primaryError?.message || primaryError || "");
        // Facebook has served the legacy Messenger history document with a
        // valid batch tail but no message_thread payload for some sessions.
        // Retry once with the alternate, independently documented history
        // document before surfacing a failure to the app.
        if (!/invalid message_thread response|GraphQL batch reported an error/i.test(message)) {
          throw primaryError;
        }
        logError?.("getThreadHistoryGraphQL.primary", primaryError);
        return requestHistory("1860982147341344", true).catch(async (fallbackError: Loose) => {
          logError?.("getThreadHistoryGraphQL.compatibility", fallbackError);
          try {
            // Mercury still handles a valid new direct conversation with no messages.
            return await requestMercuryHistory(String(threadID), Number(amount), timestamp);
          } catch (mercuryError: Loose) {
            const primaryMessage = String(primaryError?.message || primaryError || "primary query failed");
            const fallbackMessage = String(fallbackError?.message || fallbackError || "compatibility query failed");
            const mercuryMessage = String(mercuryError?.message || mercuryError || "Mercury query failed");
            const combined = new Error(
              "getThreadHistory: GraphQL and Mercury history queries failed (" +
              primaryMessage.slice(0, 180) + "; " + fallbackMessage.slice(0, 180) +
              "; " + mercuryMessage.slice(0, 180) + ")"
            );
            (combined as Error & { cause?: Loose }).cause = mercuryError;
            throw combined;
          }
        });
      })
      .then((messages: Loose) => cb(null, messages))
      .catch((error: Loose) => {
        logError?.("getThreadHistoryGraphQL", error);
        cb(error);
      });

    return promise;
  };
}
