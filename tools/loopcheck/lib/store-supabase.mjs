// Supabase over plain HTTPS/REST: PostgREST for rows, Storage for objects.
// Deliberately no SDK, because both apps do the same thing by hand and this is
// the reference implementation of docs/PROTOCOL.md §5.

import { MAX_UPLOAD_BYTES, classifyError } from './protocol.mjs';
import { StoreError } from './errors.mjs';

function jwtRole(key) {
  const parts = String(key).split('.');
  if (parts.length !== 3) return null;
  try {
    const padded = parts[1].replace(/-/g, '+').replace(/_/g, '/');
    const json = JSON.parse(Buffer.from(padded, 'base64').toString('utf8'));
    return typeof json.role === 'string' ? json.role : null;
  } catch {
    return null;
  }
}

export function createSupabaseStore({ url, apiKey, email, password, log = () => {} }) {
  if (!/^https?:\/\/.+/i.test(String(url ?? ''))) {
    throw new Error('E_CONFIG: SUPABASE_URL must be an http(s) URL');
  }
  const base = String(url).replace(/\/+$/, '');
  const key = String(apiKey ?? '');
  if (!key) throw new Error('E_CONFIG: SUPABASE_PUBLISHABLE_KEY is required');

  // Requirement 2: only the publishable key may ever be in a client.
  if (/^sb_secret_/i.test(key)) {
    throw new Error('E_CONFIG: that is an sb_secret_ key; clients use the publishable key (sb_publishable_…)');
  }
  if (jwtRole(key) === 'service_role') {
    throw new Error('E_CONFIG: that is a service_role key; refusing to run with a key that bypasses RLS');
  }

  let session = null;

  async function fetchRaw(pathname, { method = 'GET', body, headers = {}, auth = true, retryOn401 = true } = {}) {
    const send = async () =>
      fetch(base + pathname, {
        method,
        headers: {
          apikey: key,
          ...(auth && session ? { Authorization: `Bearer ${session.accessToken}` } : {}),
          ...headers,
        },
        body,
      });

    let res;
    try {
      res = await send();
    } catch (err) {
      const info = classifyError({ cause: err });
      throw new StoreError({ ...info, detail: err.message });
    }

    if (res.status === 401 && retryOn401 && session?.refreshToken) {
      await refreshSession();
      try {
        res = await send();
      } catch (err) {
        const info = classifyError({ cause: err });
        throw new StoreError({ ...info, detail: err.message });
      }
    }
    return res;
  }

  async function request(pathname, opts) {
    const res = await fetchRaw(pathname, opts);
    if (res.ok) return res;
    const text = await res.text().catch(() => '');
    const info = classifyError({
      status: res.status,
      body: text,
      headers: Object.fromEntries(res.headers),
    });
    throw new StoreError({ ...info, status: res.status, detail: text.slice(0, 500) });
  }

  async function refreshSession() {
    const res = await fetch(`${base}/auth/v1/token?grant_type=refresh_token`, {
      method: 'POST',
      headers: { apikey: key, 'Content-Type': 'application/json' },
      body: JSON.stringify({ refresh_token: session.refreshToken }),
    });
    const text = await res.text();
    if (!res.ok) {
      session = null;
      const info = classifyError({ status: res.status, body: text });
      throw new StoreError({ ...info, status: res.status, detail: text.slice(0, 300) });
    }
    const json = JSON.parse(text);
    session = {
      accessToken: json.access_token,
      refreshToken: json.refresh_token ?? session.refreshToken,
      userId: json.user?.id ?? session.userId,
      expiresAt: Date.now() + (json.expires_in ?? 3600) * 1000,
    };
    log('refreshed the access token');
  }

  return {
    kind: 'supabase',

    get userId() {
      return session?.userId ?? null;
    },

    async signIn(creds = {}) {
      const mail = creds.email ?? email;
      const secret = creds.password ?? password;
      if (!mail || !secret) {
        throw new Error('E_CONFIG: SUPABASE_EMAIL and SUPABASE_PASSWORD are required for a live run');
      }
      const res = await fetch(`${base}/auth/v1/token?grant_type=password`, {
        method: 'POST',
        headers: { apikey: key, 'Content-Type': 'application/json' },
        body: JSON.stringify({ email: mail, password: secret }),
      });
      const text = await res.text();
      if (!res.ok) {
        const info = classifyError({ status: res.status, body: text });
        throw new StoreError({ ...info, status: res.status, detail: text.slice(0, 300) });
      }
      const json = JSON.parse(text);
      session = {
        accessToken: json.access_token,
        refreshToken: json.refresh_token,
        userId: json.user?.id,
        expiresAt: Date.now() + (json.expires_in ?? 3600) * 1000,
      };
      if (!session.userId) throw new Error('E_AUTH_INVALID: the token response had no user id');
      return { userId: session.userId };
    },

    async insertPending(row) {
      try {
        const res = await request('/rest/v1/photos', {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            Prefer: 'return=representation,resolution=ignore-duplicates',
          },
          body: JSON.stringify(row),
        });
        const rows = await res.json();
        return { row: rows[0] ?? null, duplicate: rows.length === 0 };
      } catch (err) {
        // A unique violation is the duplicate path, not a failure.
        if (err.code === 'E_CONFLICT') {
          return { row: await this.findByHash(row.content_hash), duplicate: true };
        }
        throw err;
      }
    },

    async findByHash(contentHash) {
      const res = await request(
        `/rest/v1/photos?content_hash=eq.${encodeURIComponent(contentHash)}&select=*&limit=1`,
      );
      const rows = await res.json();
      return rows[0] ?? null;
    },

    async getRow(id) {
      const res = await request(`/rest/v1/photos?id=eq.${encodeURIComponent(id)}&select=*&limit=1`);
      const rows = await res.json();
      return rows[0] ?? null;
    },

    async listByState(state, { limit = 100 } = {}) {
      const select = 'id,content_hash,byte_size,mime_type,object_key,original_filename,captured_at,created_at,state,download_count';
      const res = await request(
        `/rest/v1/photos?state=eq.${encodeURIComponent(state)}`
        + `&select=${select}&order=created_at.asc&limit=${limit}`,
      );
      return res.json();
    },

    async markState({ id, from, patch, actor = 'consumer' }) {
      // Compare-and-set: the filter is the concurrency control, so two clients
      // racing on the same row both succeed-and-noop rather than clobbering.
      const res = await request(
        `/rest/v1/photos?id=eq.${encodeURIComponent(id)}&state=eq.${encodeURIComponent(from)}`,
        {
          method: 'PATCH',
          headers: { 'Content-Type': 'application/json', Prefer: 'return=representation' },
          body: JSON.stringify(patch),
        },
      );
      const rows = await res.json();
      if (rows.length === 0) log(`CAS lost: ${id} was no longer ${from} (${actor})`);
      return rows[0] ?? null;
    },

    async uploadObject({ key: objectKey, bytes, mimeType }) {
      if (bytes.length > MAX_UPLOAD_BYTES) {
        throw new StoreError({ code: 'E_TOO_LARGE', detail: `${bytes.length} bytes > ${MAX_UPLOAD_BYTES}` });
      }
      await request(`/storage/v1/object/photos/${objectKey}`, {
        method: 'POST',
        headers: {
          'Content-Type': mimeType,
          'x-upsert': 'true',
          'cache-control': 'max-age=3600',
        },
        body: bytes,
      });
      return { key: objectKey, size: bytes.length };
    },

    async headObject(objectKey) {
      const res = await fetchRaw(`/storage/v1/object/photos/${objectKey}`, { method: 'HEAD' });
      if (res.status === 200) {
        return { exists: true, size: Number(res.headers.get('content-length') ?? '0') };
      }
      if (res.status === 404 || res.status === 400) return { exists: false, size: 0 };
      const text = await res.text().catch(() => '');
      throw new StoreError({ ...classifyError({ status: res.status, body: text }), status: res.status });
    },

    async downloadObject(objectKey) {
      const res = await request(`/storage/v1/object/photos/${objectKey}`);
      return Buffer.from(await res.arrayBuffer());
    },

    async deleteObject(objectKey) {
      const res = await fetchRaw(`/storage/v1/object/photos/${objectKey}`, { method: 'DELETE' });
      if (res.status === 200) return { deleted: true };
      // Supabase answers 400/404 for an object that is already gone.
      if (res.status === 400 || res.status === 404) return { deleted: false };
      const text = await res.text().catch(() => '');
      throw new StoreError({ ...classifyError({ status: res.status, body: text }), status: res.status });
    },

    async keepAlive() {
      await request('/rest/v1/photos?select=id&limit=1');
      return { ok: true };
    },

    async usage() {
      // The real figure needs a Management API token, which requirement 2 forbids
      // in a client; see docs/PROVIDER_DECISION.md (egress caveat).
      return { objects: null, bytes: null, note: 'app-side accounting only' };
    },
  };
}
