import { randomUUID } from "node:crypto";
import type { SignalKeyStore } from "./signal-key-store";

type Dynamic = any;

/** Unofficial Messenger ICDC application ID used by the audited reference implementation. */
export const FACEBOOK_E2EE_APP_ID = "256002347743983";
type FetchLike = (input: string | URL, init?: RequestInit) => Promise<Response>;

export interface FacebookE2EERegistrationOptions {
  fbid: string;
  fbCat: string;
  appId: string;
  cookies: string;
  userAgent: string;
  signal: Dynamic;
  store: SignalKeyStore;
  deviceId?: string;
  signedPreKeyId: number;
  fetch?: FetchLike;
  now?: () => number;
  /** Explicitly re-register an existing device only when recovery requires it. */
  force?: boolean;
}

export interface FacebookE2EERegistrationResult {
  deviceId: string;
  waDeviceId: number;
  registrationId: number;
  signedPreKeyId: number;
  icdcSequence: number;
}

function rawPublicKey(serialized: Uint8Array): Buffer {
  const bytes = Buffer.from(serialized);
  if (bytes.length === 33 && bytes[0] === 0x05) return bytes.subarray(1);
  if (bytes.length === 32) return bytes;
  throw new Error("Unexpected libsignal public key encoding");
}

function requiredText(value: unknown, label: string): string {
  if (typeof value !== "string" || !value.trim()) throw new TypeError(`${label} is required`);
  return value.trim();
}

async function postForm<T>(
  fetcher: FetchLike,
  endpoint: string,
  form: URLSearchParams,
  options: FacebookE2EERegistrationOptions
): Promise<T> {
  const requestBody = form.toString();
  const response = await fetcher(`https://reg-e2ee.facebook.com/v2/${endpoint}`, {
    method: "POST",
    headers: {
      "Content-Type": "application/x-www-form-urlencoded; charset=UTF-8",
      "Accept": "application/json",
      "Accept-Language": "en-US,en;q=0.9",
      "User-Agent": options.userAgent,
      "Origin": "https://www.messenger.com",
      "Referer": "https://www.messenger.com/messages/",
      "Cookie": options.cookies,
      "Sec-Fetch-Dest": "empty",
      "Sec-Fetch-Mode": "cors",
      "Sec-Fetch-Site": "cross-site"
    },
    body: requestBody
  });
  if (!response.ok) {
    const safeURL = (value: string, base?: string) => {
      try {
        const parsed = new URL(value, base);
        return parsed.origin + parsed.pathname;
      } catch {
        return "unavailable";
      }
    };
    const responseURL = safeURL(response.url || `https://reg-e2ee.facebook.com/v2/${endpoint}`);
    const locationHeader = typeof response.headers?.get === "function" ? response.headers.get("location") : null;
    const location = locationHeader ? `; location=${safeURL(locationHeader, responseURL)}` : "";
    const contentType = response.headers?.get?.("content-type") || "unknown";
    let responseBytes = 0;
    let responseKeys = "unavailable";
    let responseCode = "unavailable";
    // Read only for diagnostics. Never log or expose raw response text, CAT, cookies, or tokens.
    if (typeof response.text === "function") {
      const responseText = await response.text().catch(() => "");
      responseBytes = Buffer.byteLength(responseText);
      try {
        const parsed = JSON.parse(responseText) as Record<string, unknown>;
        responseKeys = Object.keys(parsed).sort().join(",") || "none";
        const numericCode = [parsed.error_code, parsed.errorCode, parsed.code, parsed.error_subcode]
          .find((value) => typeof value === "number" && Number.isFinite(value));
        if (typeof numericCode === "number") responseCode = String(numericCode);
      } catch {
        responseKeys = "non-json";
      }
    }
    // Only metadata is included; response values and secrets are deliberately excluded.
    throw new Error(
      `Facebook E2EE ${endpoint} failed: HTTP ${response.status} (url=${responseURL}; redirected=${response.redirected === true}; requestBodyBytes=${Buffer.byteLength(requestBody)}; responseBodyBytes=${responseBytes}; contentType=${contentType}; responseKeys=${responseKeys}; responseCode=${responseCode}; fields=${Array.from(form.keys()).join(",")}${location})`
    );
  }
  return await response.json() as T;
}

/**
 * Registers a libsignal identity as a Messenger E2EE device directly.
 * The caller must persist deviceId alongside this account's SignalKeyStore and reuse it.
 */
export async function registerFacebookE2EEDevice(
  options: FacebookE2EERegistrationOptions
): Promise<FacebookE2EERegistrationResult> {
  const fbid = requiredText(options?.fbid, "fbid");
  const fbCat = requiredText(options?.fbCat, "fbCat");
  if (!/^[A-Za-z0-9+/_-]+={0,2}$/.test(fbCat)) throw new Error("Facebook returned a malformed CAT token");
  const normalizedCAT = fbCat.replace(/-/g, "+").replace(/_/g, "/").replace(/=+$/, "");
  const catBytes = Buffer.from(normalizedCAT, "base64");
  if (!catBytes.length || catBytes.toString("base64").replace(/=+$/, "") !== normalizedCAT) {
    throw new Error("Facebook returned an invalid CAT token encoding");
  }
  const appId = requiredText(options?.appId, "appId");
  requiredText(options?.cookies, "cookies");
  requiredText(options?.userAgent, "userAgent");
  if (!options.signal?.PrivateKey || !options.store) throw new TypeError("libsignal and SignalKeyStore are required");

  const fetcher = options.fetch || fetch;
  const existingDevice = options.store.getDeviceRecord();
  const registrationId = options.store.getRegistrationId();
  const identity = options.store.getIdentityKeyPair();
  if (!registrationId || !identity) throw new Error("Signal identity and registration ID must be initialized first");

  if (existingDevice && !options.force && (!options.deviceId || options.deviceId === existingDevice.deviceId)) {
    return {
      deviceId: existingDevice.deviceId,
      waDeviceId: existingDevice.waDeviceId,
      registrationId,
      signedPreKeyId: options.signedPreKeyId,
      icdcSequence: existingDevice.icdcSequence
    };
  }
  const deviceId = options.deviceId || existingDevice?.deviceId || randomUUID();

  if (!Number.isSafeInteger(options.signedPreKeyId) || options.signedPreKeyId < 0) {
    throw new TypeError("signedPreKeyId must be a non-negative integer");
  }
  const availableSigned = options.store.loadSignedPreKey(options.signedPreKeyId) || (() => {
    throw new Error("A persisted signed prekey is required before Facebook device registration");
  })();

  const identityPublic = rawPublicKey(Buffer.from(identity.publicKey, "base64"));
  const signedPublic = rawPublicKey(Buffer.from(availableSigned.publicKey, "base64"));
  // CAT is an opaque base64 token. Keep the exact same canonical base64
  // representation for the Messenger registration endpoint; decoding it as UTF-8 corrupts
  // arbitrary token bytes and can inflate the form body with replacement chars.
  const normalizedCATBase64 = catBytes.toString("base64");
  const timestamp = Math.floor((options.now ? options.now() : Date.now()) / 1000);
  const regId = Buffer.alloc(4);
  regId.writeUInt32BE(registrationId);
  const signedId = Buffer.alloc(4);
  signedId.writeUInt32BE(availableSigned.keyId);
  const form = new URLSearchParams({
    fbid,
    fb_cat: normalizedCATBase64,
    app_id: appId,
    device_id: deviceId,
    e_regid: regId.toString("base64"),
    e_keytype: Buffer.from([0x05]).toString("base64"),
    e_ident: identityPublic.toString("base64"),
    e_skey_id: signedId.subarray(1).toString("base64"),
    e_skey_val: signedPublic.toString("base64"),
    e_skey_sig: Buffer.from(availableSigned.signature, "base64").toString("base64")
  });
  const registered = await postForm<{ status?: number; wa_device_id?: number }>(
    fetcher, "fb_register_v2", form, options
  );
  if (registered.status !== 200 || !Number.isSafeInteger(registered.wa_device_id) ||
      Number(registered.wa_device_id) < 1) {
    throw new Error("Facebook rejected E2EE device registration or returned an invalid device ID");
  }
  const result = {
    deviceId,
    waDeviceId: Number(registered.wa_device_id),
    registrationId,
    signedPreKeyId: availableSigned.keyId,
    icdcSequence: existingDevice?.icdcSequence ?? 0
  };
  await options.store.setDeviceRecord({
    deviceId,
    waDeviceId: result.waDeviceId,
    registeredAt: timestamp,
    icdcSequence: result.icdcSequence
  });
  return result;
}
