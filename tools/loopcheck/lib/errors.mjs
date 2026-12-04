// A coded error, so callers can branch on the shared codes in docs/PROTOCOL.md §7.

export class StoreError extends Error {
  constructor({ code, status = null, retryable = false, action = 'fail', maybePaused = false, retryAfterMs, detail }) {
    const suffix = status ? ` (HTTP ${status})` : '';
    super(`${code}${suffix}${detail ? `: ${detail}` : ''}`);
    this.name = 'StoreError';
    this.code = code;
    this.status = status;
    this.retryable = retryable;
    this.action = action;
    this.maybePaused = maybePaused;
    if (retryAfterMs !== undefined) this.retryAfterMs = retryAfterMs;
    this.detail = detail;
  }
}
