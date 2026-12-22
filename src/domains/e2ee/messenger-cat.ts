export const FACEBOOK_CAT_GRAPHQL_DOC_ID = "23999698219677129";
export interface FacebookCATRequestOptions {
  fbid: string;
  fbDtsg?: string;
  cookies: string;
  userAgent: string;
  request: (form: Record<string, string>) => Promise<unknown>;
}

function responseMetadata(value: unknown): string {
  if (!value || typeof value !== "object") return "type=" + (value === null ? "null" : typeof value);
  const record = value as Record<string, unknown>;
  const headers = record.headers as Record<string, unknown> | undefined;
  let contentType = headers?.["content-type"] ?? headers?.["Content-Type"];
  if (contentType && typeof contentType !== "string") contentType = undefined;
  const status = typeof record.status === "number" ? record.status : undefined;
  const keys = Object.keys(record).filter((key) => !["config", "request", "headers"].includes(key)).slice(0, 12);
  return [
    "type=object",
    status === undefined ? undefined : "status=" + status,
    contentType ? "content-type=" + contentType : undefined,
    keys.length ? "keys=" + keys.join(",") : undefined
  ].filter(Boolean).join("; ");
}

function parseJSONText(value: string): unknown {
  const normalized = value.replace(/^for\s*\(;;\);\s*/, "").trim();
  try {
    return JSON.parse(normalized);
  } catch {
    throw new Error("Messenger CAT GraphQL response was not valid JSON");
  }
}

/**
 * Accepts raw GraphQL text, parsed GraphQL JSON, and Axios response objects.
 * Metadata in errors is deliberately limited to non-secret transport details.
 */
function parseResponse(value: unknown): unknown {
  if (typeof value === "string") return parseJSONText(value);
  if (Buffer.isBuffer(value)) return parseJSONText(value.toString("utf8"));
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw new Error("Messenger CAT request returned an unsupported response body (" + responseMetadata(value) + ")");
  }

  const record = value as Record<string, unknown>;
  if (typeof record.data === "string") return parseJSONText(record.data);
  if (Buffer.isBuffer(record.data)) return parseJSONText(record.data.toString("utf8"));
  if (typeof record.body === "string") return parseJSONText(record.body);
  if (Buffer.isBuffer(record.body)) return parseJSONText(record.body.toString("utf8"));

  // Axios exposes the HTTP response envelope; its data may already be parsed JSON.
  const isHttpResponse = typeof record.status === "number" || record.headers !== undefined ||
    record.config !== undefined || record.request !== undefined;
  if (isHttpResponse && record.data && typeof record.data === "object" && !Array.isArray(record.data)) {
    return record.data;
  }
  if (isHttpResponse && record.body && typeof record.body === "object" && !Array.isArray(record.body)) {
    return record.body;
  }

  // A plain parsed GraphQL envelope is already the payload.
  return record;
}

/**
 * Fetches the Messenger Crypto Auth Token using the authenticated FCA session.
 * The GraphQL document ID is an unofficial, versioned protocol observation and
 * can change independently of the public FCA API.
 */
export async function fetchFacebookCryptoAuthToken(options: FacebookCATRequestOptions): Promise<string> {
  if (!options || !/^\d+$/.test(String(options.fbid || ""))) {
    throw new TypeError("A numeric Facebook account ID is required to fetch CAT");
  }
  if (!options.fbDtsg?.trim()) throw new Error("Facebook fb_dtsg is required to fetch Messenger CAT");
  if (!options.cookies?.trim() || !options.userAgent?.trim()) {
    throw new Error("Authenticated Facebook cookies and user agent are required to fetch Messenger CAT");
  }
  if (typeof options.request !== "function") throw new TypeError("An authenticated FCA GraphQL request adapter is required");

  const form = {
    fb_dtsg: options.fbDtsg,
    variables: "{}",
    doc_id: FACEBOOK_CAT_GRAPHQL_DOC_ID,
    __user: options.fbid,
    __a: "1",
    __jssesw: "1",
    server_timestamps: "true"
  };
  const raw = await options.request(form);
  const parsed = parseResponse(raw);
  const envelope = parsed && typeof parsed === "object" ? parsed as Record<string, unknown> : undefined;
  const data = envelope?.data && typeof envelope.data === "object"
    ? envelope.data as Record<string, unknown>
    : envelope;
  const token = (data?.secure_message_over_wa_cat_query as Record<string, unknown> | undefined)?.encrypted_serialized_cat;
  if (typeof token === "string" && token.trim()) return token;

  if (Array.isArray(envelope?.errors) && envelope.errors.length) {
    throw new Error("Messenger CAT GraphQL response contained " + envelope.errors.length + " error(s); " + responseMetadata(raw));
  }
  throw new Error("Messenger CAT was missing from the GraphQL response; " + responseMetadata(raw));
}
