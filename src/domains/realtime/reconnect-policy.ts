export interface MqttReconnectDelayOptions {
  attempt: number;
  baseDelayMs: number;
  maxDelayMs?: number;
  jitterMs?: number;
  random?: number;
}

/**
 * Normalize common Facebook authentication error shapes without exposing cookie data.
 */
function normalizeFacebookAuthErrorText(message: unknown): string {
  return typeof message === "string"
    ? message
    : message && typeof message === "object"
      ? [
          (message as Record<string, unknown>).error,
          (message as Record<string, unknown>).message,
          (message as Record<string, unknown>).code
        ].filter((part) => part !== undefined && part !== null).join(" ")
      : String(message ?? "");
}

export type FacebookAuthFailureReason =
  | "login_blocked"
  | "account_inactive"
  | "not_logged_in"
  | "auth_error";

/**
 * Only explicit Facebook authentication responses should invalidate a session.
 * Transport failures and malformed/unexpected GraphQL responses are retryable,
 * not proof that the account has been logged out.
 */
export function isDefinitiveFacebookAuthError(message: unknown): boolean {
  const text = normalizeFacebookAuthErrorText(message);
  return /not[\s_-]+logged[\s_-]+in|blocked[\s_-]+the[\s_-]+login|login[\s_-]?blocked|account[\s_-]?inactive|login[\s_-]+required|please[\s_-]+log[\s_-]+in[\s_-]+to[\s_-]+your[\s_-]+account|session[\s_-]+expired|invalid[\s_-]+session|1357001|\b401\b|\b403\b/i.test(text);
}

/** Preserve a meaningful auth reason for downstream integrations. */
export function getFacebookAuthFailureReason(message: unknown): FacebookAuthFailureReason {
  const text = normalizeFacebookAuthErrorText(message);
  if (/blocked[\s_-]+the[\s_-]+login|login[\s_-]?blocked/i.test(text)) return "login_blocked";
  if (/account[\s_-]?inactive/i.test(text)) return "account_inactive";
  if (/not[\s_-]+logged[\s_-]+in/i.test(text)) return "not_logged_in";
  return "auth_error";
}

export interface MqttCycleReadiness {
  connected: boolean;
  reconnectPending?: boolean;
  getSeqRetryPending?: boolean;
  getSeqInFlight?: boolean;
  syncPending?: boolean;
  reconnectAttempts?: number;
  stopRequested?: boolean;
  ending?: boolean;
  cycling?: boolean;
}

/**
 * A periodic MQTT cycle is safe only after the current connection has completed
 * its initial sync and has no reconnect or sequence-ID work in flight.
 */
export function isMqttCycleSafe(state: MqttCycleReadiness): boolean {
  if (!state || state.connected !== true) return false;
  if (state.reconnectPending || state.getSeqRetryPending || state.getSeqInFlight || state.syncPending) return false;
  if (Number(state.reconnectAttempts || 0) > 0) return false;
  if (state.stopRequested || state.ending || state.cycling) return false;
  return true;
}

/** Exponential reconnect backoff with bounded jitter. Attempt numbers start at one. */
export function getMqttReconnectDelay(options: MqttReconnectDelayOptions): number {
  const attempt = Math.max(1, Math.floor(Number(options.attempt) || 1));
  const base = Math.max(1, Math.floor(Number(options.baseDelayMs) || 1));
  const max = Math.max(base, Math.floor(Number(options.maxDelayMs) || 30000));
  const jitter = Math.max(0, Math.floor(Number(options.jitterMs) || 0));
  const random = Math.min(0.999999, Math.max(0, Number(options.random) || 0));
  const exponential = Math.min(max, base * Math.pow(2, Math.min(attempt - 1, 30)));
  return Math.min(max, exponential + Math.floor(random * (jitter + 1)));
}

/** Decode an MQTT JSON payload without allowing malformed frames to escape the handler. */
export function parseMqttJsonPayload(payload: unknown): Record<string, Loose> | null {
  try {
    const text = Buffer.isBuffer(payload) ? payload.toString("utf8") : payload;
    const value = typeof text === "string" ? JSON.parse(text) : text;
    return value !== null && typeof value === "object" && !Array.isArray(value)
      ? value as Record<string, Loose>
      : null;
  } catch {
    return null;
  }
}
