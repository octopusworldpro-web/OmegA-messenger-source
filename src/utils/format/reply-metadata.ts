/**
 * Preserve Facebook reply/quote references before FCA normalizes message payloads.
 * The Android renderer resolves these references against the loaded conversation history.
 */
export function extractReplyMetadata(value: Loose, depth = 0): Loose | null {
  if (value == null || depth > 12) return null;

  if (Array.isArray(value)) {
    const entries = value.map((item) => extractReplyMetadata(item, depth + 1)).filter((item) => item != null);
    return entries.length > 0 ? entries : null;
  }

  if (typeof value !== "object") return null;

  const metadata: Record<string, Loose> = {};
  for (const [key, child] of Object.entries(value as Record<string, Loose>)) {
    if (/(reply|repl(?:ied)|quote|reference|source.?message)/i.test(key)) {
      metadata[key] = child;
      continue;
    }

    if (child != null && typeof child === "object") {
      const nested = extractReplyMetadata(child, depth + 1);
      if (nested != null) metadata[key] = nested;
    }
  }

  return Object.keys(metadata).length > 0 ? metadata : null;
}
