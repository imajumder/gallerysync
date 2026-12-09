// Protocol primitives for version 1 (docs/PROTOCOL.md).
// Deliberately dependency-free and shared with the tests, so the vectors in
// shared/testvectors/ exercise the same functions the loop uses.

import crypto from 'node:crypto';

export const PROTOCOL_VERSION = 2;
export const MAX_UPLOAD_BYTES = 50 * 1024 * 1024;
export const TUS_THRESHOLD_BYTES = 6 * 1024 * 1024;
export const MAX_FILENAME_CHARS = 120;
export const TOMBSTONE_RETENTION_DAYS = 365;
export const ABANDON_AFTER_DAYS = 14;

export const STATES = Object.freeze(['pending', 'uploaded', 'downloaded', 'purged']);

const MIME_EXT = Object.freeze({
  'image/jpeg': 'jpg',
  'image/png': 'png',
  'image/webp': 'webp',
  'image/heic': 'heic',
  'image/heif': 'heif',
  'video/mp4': 'mp4',
  'video/3gpp': '3gp',
  'video/webm': 'webm',
  'video/quicktime': 'mov',
});

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const HASH_RE = /^[0-9a-f]{64}$/;
const RESERVED_WIN = /^(con|prn|aux|nul|com[1-9]|lpt[1-9])$/i;
const ILLEGAL_FILENAME = /[\u0000-\u001f\u007f<>:"/\\|?*]/g;

const ALLOWED_TRANSITIONS = new Map([
  ['pending>uploaded', ['producer']],
  ['pending>purged', ['producer', 'consumer']],
  ['uploaded>downloaded', ['consumer']],
  ['downloaded>purged', ['consumer']],
]);

export function sha256Hex(bytes) {
  return crypto.createHash('sha256').update(bytes).digest('hex');
}

export function extensionForMime(mimeType) {
  const ext = MIME_EXT[mimeType];
  if (!ext) {
    throw new Error(
      `E_UNSUPPORTED_MIME: ${mimeType} (allowed: ${Object.keys(MIME_EXT).join(', ')})`,
    );
  }
  return ext;
}

/** Content-addressed object key: owner/hh/<sha256>.<ext> */
export function objectKey({ ownerId, contentHash, mimeType }) {
  if (!UUID_RE.test(String(ownerId))) throw new Error(`E_BAD_OWNER: ${ownerId}`);
  if (!HASH_RE.test(String(contentHash))) throw new Error(`E_BAD_HASH: ${contentHash}`);
  const ext = extensionForMime(mimeType);
  return `${ownerId}/${String(contentHash).slice(0, 2)}/${contentHash}.${ext}`;
}

export function isTransitionAllowed(from, to, actor) {
  if (!STATES.includes(from) || !STATES.includes(to)) return false;
  if (from === to) return from !== 'purged';
  const actors = ALLOWED_TRANSITIONS.get(`${from}>${to}`);
  return Boolean(actors && actors.includes(actor));
}

export function assertTransition(from, to, actor) {
  if (!STATES.includes(from) || !STATES.includes(to)) {
    throw new Error(`E_STATE: unknown state ${from} -> ${to}`);
  }
  if (!isTransitionAllowed(from, to, actor)) {
    throw new Error(`E_STATE: illegal transition ${from} -> ${to} by ${actor}`);
  }
  return true;
}

/**
 * Filename to write on Windows, from hostile metadata (docs/PROTOCOL.md §8).
 * The extension always comes from mime_type, never from the supplied name.
 */
export function sanitizeFilename({ originalFilename, contentHash, mimeType }) {
  const ext = extensionForMime(mimeType);
  let name = typeof originalFilename === 'string' ? originalFilename : '';

  name = name.split(/[\\/]/).pop() ?? '';
  name = name.replace(ILLEGAL_FILENAME, '');
  name = name.replace(/\s+/g, ' ').trim();
  name = name.replace(/^[.\s]+/, '').replace(/[.\s]+$/, '');

  let stem = name;
  const dot = stem.lastIndexOf('.');
  if (dot > 0) stem = stem.slice(0, dot);
  stem = stem.replace(/[.\s]+$/, '').trim();

  if (RESERVED_WIN.test(stem)) stem = `_${stem}`;

  const maxStem = MAX_FILENAME_CHARS - 1 - ext.length;
  if (stem.length > maxStem) stem = stem.slice(0, maxStem);
  if (stem.length === 0) stem = `photo-${String(contentHash).slice(0, 8)}`;

  return `${stem}.${ext}`;
}

function retryAfterMsOf(headers) {
  const raw = headers?.['retry-after'] ?? headers?.['Retry-After'];
  if (raw === undefined || raw === null || raw === '') return undefined;
  const seconds = Number(raw);
  if (Number.isFinite(seconds)) return Math.max(0, Math.round(seconds * 1000));
  const when = Date.parse(String(raw));
  return Number.isFinite(when) ? Math.max(0, when - Date.now()) : undefined;
}

function transportCode(cause) {
  if (!cause) return null;
  if (typeof cause === 'string') return cause;
  const code = cause.code ?? cause.cause?.code ?? cause.errno;
  return typeof code === 'string' ? code : null;
}

function result(code, retryable, action, extra = {}) {
  const out = { code, retryable, action, maybePaused: false };
  for (const [k, v] of Object.entries(extra)) {
    if (v !== undefined) out[k] = v;
  }
  return out;
}

/** One failure -> one code, one retry decision, one action (docs/PROTOCOL.md §7). */
export function classifyError({ status, body, headers = {}, cause } = {}) {
  const text = typeof body === 'string' ? body : JSON.stringify(body ?? '');
  const lower = text.toLowerCase();

  const transport = transportCode(cause);
  if (transport && /^(ENOTFOUND|EAI_AGAIN|ENETUNREACH|EHOSTUNREACH|ECONNREFUSED|ECONNRESET|ETIMEDOUT|EPIPE|UND_ERR_)/.test(transport)) {
    // A dead hostname is also how a paused Free project looks.
    return result('E_UNREACHABLE', true, 'retry', { maybePaused: true });
  }

  if (lower.includes('23505') || lower.includes('duplicate key value')) {
    return result('E_CONFLICT', false, 'duplicate');
  }

  if (status === 540) {
    return result('E_PROJECT_PAUSED', true, 'resume-project', { maybePaused: true });
  }

  if (/pgrst20[45]|42703|schema cache/.test(lower)
      || /column .* does not exist/.test(lower)
      || /relation .* does not exist/.test(lower)) {
    return result('E_SCHEMA', false, 'migrate');
  }

  // The server's own schema refused the row or the object type: a check
  // constraint (23514) or a storage MIME refusal (415) means the project is
  // behind this client, exactly like a missing column.
  if (status === 415 || lower.includes('23514')) {
    return result('E_SCHEMA', false, 'migrate');
  }

  if (status === 401) {
    if (/expired/.test(lower)) return result('E_AUTH_EXPIRED', true, 'refresh-then-retry');
    if (/missing|no api key|api key/.test(lower)) return result('E_AUTH_MISSING', false, 'fail');
    return result('E_AUTH_INVALID', false, 'fail');
  }

  if (status === 403 || lower.includes('42501') || lower.includes('row-level security')) {
    return result('E_FORBIDDEN', false, 'fail');
  }

  if (/storage limit|quota/.test(lower)) {
    return result('E_STORAGE_QUOTA', false, 'fail');
  }

  if (status === 413 || /maximum allowed size|payload too large/.test(lower)) {
    return result('E_TOO_LARGE', false, 'fail');
  }

  if (status === 429) {
    return result('E_RATE_LIMITED', true, 'retry', { retryAfterMs: retryAfterMsOf(headers) });
  }

  if (status === 404) return result('E_NOT_FOUND', false, 'repair');
  if (status === 409) return result('E_CONFLICT', false, 'duplicate');

  if (lower.includes('22000') || /illegal transition/.test(lower)) {
    return result('E_STATE', false, 'repair');
  }

  if (status >= 500) {
    return result('E_SERVER', true, 'retry', { retryAfterMs: retryAfterMsOf(headers) });
  }

  return result('E_UNKNOWN', false, 'fail');
}

/** Capped exponential backoff; a Retry-After header always wins. */
export function backoffMs(attempt, retryAfterMs) {
  if (retryAfterMs !== undefined && retryAfterMs !== null) return retryAfterMs;
  const capped = Math.min(300_000, 1_000 * 2 ** Math.max(0, attempt - 1));
  const jitter = 1 + (Math.random() * 0.4 - 0.2);
  return Math.round(capped * jitter);
}
