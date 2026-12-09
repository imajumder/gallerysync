// Local stand-in for Supabase, used when no project (and no credentials) are
// available. It is not a mock in the "returns whatever you want" sense: it
// enforces the same rules the real backend does — per-owner visibility (RLS),
// unique (owner, hash), content-addressed keys, the state machine, the 50 MiB
// cap — and persists every mutation to disk before returning, so the kill/resume
// tests exercise the real crash windows rather than a happy in-memory path.

import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

import { MAX_UPLOAD_BYTES, assertTransition } from './protocol.mjs';
import { readJson, writeJsonAtomic, writeFileAtomic } from './journal.mjs';
import { StoreError } from './errors.mjs';

const HASH_RE = /^[0-9a-f]{64}$/;
const MIME_TYPES = new Set([
  'image/jpeg', 'image/png', 'image/webp', 'image/heic', 'image/heif',
  'video/mp4', 'video/3gpp', 'video/webm', 'video/quicktime',
]);
const KEY_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\/[0-9a-f]{2}\/[0-9a-f]{64}\.(jpg|png|webp|heic|heif|mp4|3gp|webm|mov)$/;

const clone = (value) => JSON.parse(JSON.stringify(value));
const nowIso = () => new Date().toISOString();

function uuidFrom(seed) {
  const hex = crypto.createHash('sha256').update(String(seed)).digest('hex');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-4${hex.slice(13, 16)}-8${hex.slice(17, 20)}-${hex.slice(20, 32)}`;
}

export function createSimStore({ dir, log = () => {} }) {
  const objectsDir = path.join(dir, 'objects');
  const dbFile = path.join(dir, 'db.json');
  fs.mkdirSync(objectsDir, { recursive: true });

  const db = readJson(dbFile, { users: {}, rows: [] });
  db.rows ??= [];
  let session = null;

  const save = () => writeJsonAtomic(dbFile, db);
  const owner = () => {
    if (!session) throw new StoreError({ code: 'E_AUTH_MISSING', detail: 'sign in first' });
    return session.userId;
  };
  const objectPath = (key) => {
    const resolved = path.resolve(objectsDir, ...key.split('/'));
    if (!resolved.startsWith(path.resolve(objectsDir))) {
      throw new StoreError({ code: 'E_FORBIDDEN', detail: `object key escapes the bucket: ${key}` });
    }
    return resolved;
  };

  return {
    kind: 'sim',

    get userId() {
      return session?.userId ?? null;
    },

    async signIn({ email, password } = {}) {
      if (!email || !password) {
        throw new StoreError({ code: 'E_AUTH_MISSING', detail: 'email and password are required' });
      }
      let user = db.users[email];
      if (!user) {
        // The local fake signs up on first use, so the harness needs no dashboard.
        user = {
          id: uuidFrom(email),
          email,
          passwordHash: crypto.createHash('sha256').update(password).digest('hex'),
        };
        db.users[email] = user;
        save();
      }
      if (user.passwordHash !== crypto.createHash('sha256').update(password).digest('hex')) {
        throw new StoreError({ code: 'E_AUTH_INVALID', detail: 'wrong password' });
      }
      session = { userId: user.id };
      return { userId: user.id };
    },

    async insertPending(row) {
      const user = owner();
      if (!HASH_RE.test(String(row.content_hash))) {
        throw new StoreError({ code: 'E_STATE', detail: `bad content_hash ${row.content_hash}` });
      }
      if (!Number.isInteger(row.byte_size) || row.byte_size <= 0 || row.byte_size > MAX_UPLOAD_BYTES) {
        throw new StoreError({ code: 'E_TOO_LARGE', detail: `byte_size ${row.byte_size}` });
      }
      if (!MIME_TYPES.has(row.mime_type)) {
        throw new StoreError({ code: 'E_STATE', detail: `unsupported mime_type ${row.mime_type}` });
      }
      if (!KEY_RE.test(String(row.object_key)) || !String(row.object_key).startsWith(`${user}/`)) {
        throw new StoreError({ code: 'E_FORBIDDEN', detail: `object_key not owned by ${user}` });
      }
      if (!row.device_id) throw new StoreError({ code: 'E_STATE', detail: 'device_id is required' });

      const duplicate = db.rows.some(
        (r) => r.owner_id === user && (r.content_hash === row.content_hash || r.object_key === row.object_key),
      );
      if (duplicate) return { row: null, duplicate: true };

      const full = {
        id: crypto.randomUUID(),
        owner_id: user,
        content_hash: row.content_hash,
        byte_size: row.byte_size,
        mime_type: row.mime_type,
        object_key: row.object_key,
        original_filename: row.original_filename ?? null,
        captured_at: row.captured_at ?? null,
        device_id: row.device_id,
        state: 'pending',
        uploaded_at: null,
        downloaded_at: null,
        purged_at: null,
        purged_reason: null,
        download_count: 0,
        last_error: null,
        created_at: nowIso(),
        updated_at: nowIso(),
      };
      db.rows.push(full);
      save();
      return { row: clone(full), duplicate: false };
    },

    async findByHash(contentHash) {
      const user = owner();
      const row = db.rows.find((r) => r.owner_id === user && r.content_hash === contentHash);
      return row ? clone(row) : null;
    },

    async getRow(id) {
      const user = owner();
      const row = db.rows.find((r) => r.owner_id === user && r.id === id);
      return row ? clone(row) : null;
    },

    async listByState(state, { limit = 100 } = {}) {
      const user = owner();
      return db.rows
        .filter((r) => r.owner_id === user && r.state === state)
        .sort((a, b) => String(a.created_at).localeCompare(String(b.created_at)))
        .slice(0, limit)
        .map(clone);
    },

    async markState({ id, from, patch, actor = 'consumer' }) {
      const user = owner();
      const row = db.rows.find((r) => r.owner_id === user && r.id === id);
      if (!row) return null;
      if (row.state !== from) return null;
      assertTransition(from, patch.state, actor);

      row.state = patch.state;
      if (patch.state === 'uploaded') {
        row.uploaded_at ??= nowIso();
      } else if (patch.state === 'downloaded') {
        row.downloaded_at ??= nowIso();
        row.download_count += 1;
      } else if (patch.state === 'purged') {
        row.purged_at ??= nowIso();
        row.purged_reason ??= from === 'pending' ? 'abandoned' : 'synced';
      }
      row.updated_at = nowIso();
      save();
      return clone(row);
    },

    async uploadObject({ key, bytes, mimeType }) {
      owner();
      if (!MIME_TYPES.has(mimeType)) {
        throw new StoreError({ code: 'E_STATE', detail: `unsupported mime_type ${mimeType}` });
      }
      if (bytes.length > MAX_UPLOAD_BYTES) {
        throw new StoreError({ code: 'E_TOO_LARGE', detail: `${bytes.length} bytes > ${MAX_UPLOAD_BYTES}` });
      }
      const file = objectPath(key);
      fs.mkdirSync(path.dirname(file), { recursive: true });
      writeFileAtomic(file, bytes);
      return { key, size: bytes.length };
    },

    async headObject(key) {
      try {
        const stat = fs.statSync(objectPath(key));
        return { exists: stat.isFile(), size: stat.size };
      } catch (err) {
        if (err.code === 'ENOENT') return { exists: false, size: 0 };
        throw err;
      }
    },

    async downloadObject(key) {
      const file = objectPath(key);
      try {
        return fs.readFileSync(file);
      } catch (err) {
        if (err.code === 'ENOENT') {
          throw new StoreError({ code: 'E_NOT_FOUND', status: 404, detail: `no object ${key}` });
        }
        throw err;
      }
    },

    async deleteObject(key) {
      try {
        fs.rmSync(objectPath(key));
        return { deleted: true };
      } catch (err) {
        if (err.code === 'ENOENT') return { deleted: false };
        throw err;
      }
    },

    async keepAlive() {
      const user = owner();
      return { ok: true, rows: db.rows.filter((r) => r.owner_id === user).length };
    },

    async usage() {
      let objects = 0;
      let bytes = 0;
      const walk = (current) => {
        for (const entry of fs.readdirSync(current, { withFileTypes: true })) {
          const full = path.join(current, entry.name);
          if (entry.isDirectory()) walk(full);
          else {
            objects += 1;
            bytes += fs.statSync(full).size;
          }
        }
      };
      walk(objectsDir);
      return { objects, bytes, rows: db.rows.length };
    },

    // Test-only helper: a row that belongs to somebody else, to prove that the
    // listing path cannot see it.
    _seedForeignRow(row) {
      const other = row.owner_id ?? uuidFrom('someone-else@example.invalid');
      db.rows.push({
        id: crypto.randomUUID(),
        owner_id: other,
        content_hash: row.content_hash,
        byte_size: row.byte_size ?? 4,
        mime_type: row.mime_type ?? 'image/jpeg',
        object_key: row.object_key,
        original_filename: null,
        captured_at: null,
        device_id: 'other-device',
        state: row.state ?? 'uploaded',
        uploaded_at: nowIso(),
        downloaded_at: null,
        purged_at: null,
        purged_reason: null,
        download_count: 0,
        last_error: null,
        created_at: nowIso(),
        updated_at: nowIso(),
      });
      save();
      return other;
    },

    async reset() {
      session = null;
      db.users = {};
      db.rows = [];
      save();
      fs.rmSync(objectsDir, { recursive: true, force: true });
      fs.mkdirSync(objectsDir, { recursive: true });
      log('sim store reset');
    },
  };
}
