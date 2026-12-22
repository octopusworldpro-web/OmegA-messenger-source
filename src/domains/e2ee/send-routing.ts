export type E2EESendMessagePayload = string | {
  body?: unknown;
  text?: unknown;
  attachment?: unknown;
  sticker?: unknown;
  emoji?: unknown;
  location?: unknown;
  forwardAttachmentIds?: unknown;
  mentions?: unknown;
  [key: string]: unknown;
};

export interface E2EEDirectMediaMetadata {
  fileName?: string;
  contentType?: string;
  width?: number;
  height?: number;
  seconds?: number;
  caption?: string;
  ptt?: boolean;
}
export interface E2EESendMessageRouterOptions {
  isE2EEThread: (threadID: string) => boolean;
  sendDirectText: (peerID: string, text: string) => Promise<string>;
  sendDirectMedia?: (peerID: string, media: Buffer, metadata: E2EEDirectMediaMetadata) => Promise<{ messageId?: string }>;
}

function hasMeaningfulMetadata(value: unknown): boolean {
  if (value == null || value === false) return false;
  if (typeof value === "string") return value.trim().length > 0;
  if (Array.isArray(value)) return value.length > 0;
  if (Buffer.isBuffer(value)) return value.length > 0;
  if (typeof value === "object") return Object.keys(value as Record<string, unknown>).length > 0;
  return true;
}

function toMediaChunkBuffer(chunk: unknown): Buffer {
  if (Buffer.isBuffer(chunk)) return Buffer.from(chunk);
  if (typeof chunk === "string") return Buffer.from(chunk);
  if (chunk instanceof Uint8Array) return Buffer.from(chunk);
  if (chunk instanceof ArrayBuffer) return Buffer.from(chunk);
  throw new TypeError("E2EE media attachment stream yielded an unsupported chunk type");
}

async function readMediaBytes(input: unknown): Promise<Buffer> {
  if (Buffer.isBuffer(input)) return Buffer.from(input);
  if (input instanceof Uint8Array) return Buffer.from(input);
  if (input && typeof input === "object") {
    const item = input as Record<string, unknown>;
    if (item.type === "Buffer" && Array.isArray(item.data)) return Buffer.from(item.data as number[]);
    if (Buffer.isBuffer(item.buffer)) return Buffer.from(item.buffer);
    if (Buffer.isBuffer(item.data)) return Buffer.from(item.data);
    if (item.data instanceof Uint8Array) return Buffer.from(item.data);
    const stream = input as NodeJS.ReadableStream & AsyncIterable<unknown>;
    if (typeof stream[Symbol.asyncIterator] === "function") {
      const chunks: Buffer[] = [];
      for await (const chunk of stream) chunks.push(toMediaChunkBuffer(chunk));
      const result = Buffer.concat(chunks);
      if (result.length) return result;
      throw new Error("E2EE media attachment stream is empty");
    }
    if (typeof stream.on === "function" && typeof stream.pipe === "function") {
      const chunks: Buffer[] = [];
      await new Promise<void>((resolve, reject) => {
        stream.on("data", (chunk: unknown) => chunks.push(toMediaChunkBuffer(chunk)));
        stream.once("end", resolve);
        stream.once("error", reject);
      });
      const result = Buffer.concat(chunks);
      if (result.length) return result;
    }
  }
  throw new TypeError("E2EE media attachment must be a Buffer, Uint8Array, Buffer JSON, or readable stream; pre-uploaded plaintext attachment IDs cannot be re-encrypted");
}

function attachmentMetadata(input: unknown): E2EEDirectMediaMetadata {
  const item = input && typeof input === "object" ? input as Record<string, unknown> : {};
  const fileName = String(item.filename || item.fileName || item.path || item.name || "").split(/[\\/]/).pop() || undefined;
  const contentType = String(item.contentType || item.mimeType || "").trim() || undefined;
  const ext = (fileName || "").split(".").pop()?.toLowerCase() || "";
  const inferred = contentType || (
    ["jpg","jpeg","png","gif","webp","heic","heif","bmp"].includes(ext) ? "image/" + (ext === "jpg" ? "jpeg" : ext) :
    ["mp4","mov","avi","mkv","webm","3gp","m4v"].includes(ext) ? "video/" + (ext === "mov" ? "quicktime" : ext === "3gp" ? "3gpp" : ext) :
    ["mp3","ogg","aac","flac","wav","m4a","opus"].includes(ext) ? "audio/" + (ext === "mp3" ? "mpeg" : ext) :
    "application/octet-stream"
  );
  return {
    ...(fileName ? { fileName } : {}),
    contentType: inferred,
    ...(item.width != null ? { width: Number(item.width) } : {}),
    ...(item.height != null ? { height: Number(item.height) } : {}),
    ...(item.duration != null ? { seconds: Number(item.duration) } : {}),
    ...(item.ptt || item.voice ? { ptt: true } : {})
  };
}

/**
 * Route legacy sendMessage calls for threads observed on the native E2EE
 * Inbox transport. Media bytes are encrypted by Messenger's media protocol;
 * E2EE sends never fall back to plaintext MQTT.
 */
export function createE2EESendMessageRouter(
  sendLegacy: (...args: any[]) => any,
  options: E2EESendMessageRouterOptions
) {
  if (typeof sendLegacy !== "function") throw new TypeError("sendLegacy must be a function");
  if (typeof options?.isE2EEThread !== "function" || typeof options?.sendDirectText !== "function") {
    throw new TypeError("E2EE send routing requires thread detection and a direct-text transport");
  }

  return async function sendMessage(
    message: E2EESendMessagePayload,
    threadID: string,
    callback?: ((error?: unknown, result?: unknown) => void) | string,
    replyToMessage?: string
  ) {
    const peerID = String(threadID ?? "");
    if (!options.isE2EEThread(peerID)) {
      return sendLegacy(message, threadID, callback, replyToMessage);
    }

    try {
      const body = typeof message === "string"
        ? message
        : message && typeof message === "object"
          ? String(message.body ?? message.text ?? "")
          : "";
      const payload = typeof message === "object" && message !== null ? message : {};
      const attachmentValue = (payload as Record<string, unknown>).attachment;
      const attachments = attachmentValue == null
        ? []
        : (Array.isArray(attachmentValue) && !(attachmentValue.length >= 2 && typeof attachmentValue[0] === "string")
          ? attachmentValue
          : [attachmentValue]);

      const unsupported = ["sticker", "emoji", "location", "forwardAttachmentIds", "mentions"]
        .some((key) => hasMeaningfulMetadata((payload as Record<string, unknown>)[key]));
      if (unsupported) {
        throw new Error("This E2EE message contains unsupported metadata; encrypted transport cannot send it and plaintext fallback is disabled");
      }

      let messageID: string | undefined;
      if (attachments.length) {
        if (typeof options.sendDirectMedia !== "function") {
          throw new Error("Native Messenger E2EE media transport is unavailable; plaintext fallback is disabled");
        }
        if (replyToMessage || (payload as Record<string, unknown>).replyToMessage) {
          throw new Error("E2EE media replies are not supported by the current Messenger media transport");
        }
        for (let index = 0; index < attachments.length; index++) {
          const attachment = attachments[index];
          if (Array.isArray(attachment) && attachment.length >= 2 && typeof attachment[0] === "string") {
            throw new Error("Pre-uploaded plaintext attachment IDs cannot be reused in an E2EE conversation; provide the original media bytes");
          }
          const media = await readMediaBytes(attachment);
          const metadata = attachmentMetadata(attachment);
          if (index === 0 && body) metadata.caption = body;
          const sent = await options.sendDirectMedia(peerID, media, metadata);
          if (!sent || typeof sent.messageId !== "string" || !sent.messageId) {
            throw new Error("Messenger E2EE media send returned no acknowledged message ID");
          }
          messageID = sent.messageId;
        }
      } else {
        if (body === "") throw new Error("E2EE text message body is empty");
        messageID = await options.sendDirectText(peerID, body);
      }

      const result = { body: body || null, messageID, threadID: peerID, isE2EE: true };
      if (typeof callback === "function") callback(undefined, result);
      return result;
    } catch (error) {
      if (typeof callback === "function") callback(error);
      throw error;
    }
  };
}
